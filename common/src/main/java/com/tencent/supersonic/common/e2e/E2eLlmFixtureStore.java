package com.tencent.supersonic.common.e2e;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageSerializer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * e2e 金样（golden fixtures）存储：replay 匹配 + record 落盘。
 *
 * <p>
 * 目录约定：{@code <fixturesDir>/<scenario>.json}，每个场景一个文件（{@link E2eLlmFixtureFile}）。 replay 匹配顺序：场景
 * key 精确命中（同场景多份记录时，先按指纹匹配未消费记录，唯一未消费记录按序兜底）→ 无场景 key 时按归一化 prompt 指纹全库匹配。任何未命中抛
 * {@link E2eReplayMissingException} 快速失败。
 * </p>
 *
 * <p>
 * record 把一次 live 调用的请求/响应对追加到场景文件（原子写：临时文件 + MOVE），写盘前对 apiKey
 * 等敏感串脱敏（{@link #redact}）。场景记录消费完自动进入下一轮（支持 Playwright 用例级重试）。
 * </p>
 */
@Slf4j
public class E2eLlmFixtureStore {

    /** 无场景 key 时 record 落盘的归档文件名前缀 */
    public static final String UNSCOPED_PREFIX = "unscoped-fp-";

    private static final Pattern SLUG_UNSAFE = Pattern.compile("[^0-9A-Za-z\\u4e00-\\u9fa5._-]+");
    private static final Pattern SLUG_REPEATS = Pattern.compile("-{2,}");
    private static final int SLUG_MAX_LEN = 96;

    /** 敏感信息脱敏：OpenAI 风格 key / Bearer token / apiKey 字段值 */
    private static final Pattern SENSITIVE_OPENAI_KEY = Pattern.compile("sk-[A-Za-z0-9_-]{8,}");
    private static final Pattern SENSITIVE_BEARER =
            Pattern.compile("Bearer +[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern SENSITIVE_API_KEY_FIELD = Pattern.compile(
            "([\"']?api[-_]?key[\"']?\\s*[:=]\\s*[\"']?)[A-Za-z0-9._~+/=-]{6,}([\"']?)",
            Pattern.CASE_INSENSITIVE);

    private static final String REDACTED = "***REDACTED***";

    private final Path fixturesDir;
    private final ObjectMapper mapper =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final Map<String, ScenarioState> scenarios = new ConcurrentHashMap<>();
    private final Object recordLock = new Object();
    private volatile boolean allFilesLoaded = false;

    public E2eLlmFixtureStore(Path fixturesDir) {
        this.fixturesDir = fixturesDir;
    }

    public Path getFixturesDir() {
        return fixturesDir;
    }

    /** replay：场景 key 优先，prompt 指纹兜底；未命中抛 {@link E2eReplayMissingException} */
    public E2eRecordedInteraction resolveForReplay(String scenario, String fingerprint) {
        if (scenario != null) {
            return resolveByScenario(scenario, fingerprint);
        }
        return resolveByFingerprint(fingerprint);
    }

    private E2eRecordedInteraction resolveByScenario(String scenario, String fingerprint) {
        ScenarioState state = loadScenario(scenario);
        synchronized (state) {
            List<E2eRecordedInteraction> records = state.file.getRecords();
            if (records == null || records.isEmpty()) {
                throw missing(scenario, fingerprint,
                        String.format("场景文件存在但没有任何金样记录：%s", state.path));
            }
            if (state.cursor >= records.size()) {
                // 场景记录消费完：开新一轮（支持 Playwright 用例级失败重试整段重放）
                log.info("[e2e-replay] scenario={} 金样已完整消费一轮，重置游标进入下一轮", scenario);
                state.cursor = 0;
            }
            int matched = indexOfFingerprint(records, fingerprint, state.cursor);
            if (matched >= 0) {
                state.cursor = matched + 1;
                return records.get(matched);
            }
            int remaining = records.size() - state.cursor;
            if (remaining == 1) {
                // 唯一未消费记录按序兜底（提示指纹不一致，便于排查漂移）
                log.warn(
                        "[e2e-replay] scenario={} 指纹未命中但仅剩 1 条未消费金样，按序回放（recorded fp={}，"
                                + "请求 fp={}）",
                        scenario, records.get(state.cursor).getFingerprint(), fingerprint);
                return records.get(state.cursor++);
            }
            throw missing(scenario, fingerprint,
                    String.format("场景剩余 %d 条未消费金样但指纹均不匹配（available=%s）", remaining,
                            fingerprintsSummary(records, state.cursor)));
        }
    }

    private E2eRecordedInteraction resolveByFingerprint(String fingerprint) {
        loadAllScenarioFiles();
        List<String> hitScenarios = new ArrayList<>();
        E2eRecordedInteraction hit = null;
        for (ScenarioState state : scenarios.values()) {
            synchronized (state) {
                List<E2eRecordedInteraction> records = state.file.getRecords();
                if (records == null) {
                    continue;
                }
                int idx = indexOfFingerprint(records, fingerprint, 0);
                if (idx >= 0) {
                    hit = records.get(idx);
                    hitScenarios.add(state.file.getScenario());
                }
            }
        }
        if (hit == null) {
            throw missing(null, fingerprint,
                    String.format("无 X-E2E-Scenario，按指纹在 %d 个场景文件中未命中", scenarios.size()));
        }
        if (hitScenarios.size() > 1) {
            log.warn("[e2e-replay] 指纹 {} 在多个场景中命中（{}），取第一个", fingerprint, hitScenarios);
        }
        return hit;
    }

    /** record：把一次 live 调用（请求消息 + 响应 + 流式分片）追加进场景文件并原子落盘 */
    public void recordInteraction(String scenario, List<ChatMessage> messages, String fingerprint,
            E2eRecordedInteraction interaction) {
        interaction.setFingerprint(fingerprint);
        if (interaction.getRecordedAt() == null) {
            interaction.setRecordedAt(Instant.now().toString());
        }
        if (interaction.getSource() == null) {
            interaction.setSource("record");
        }
        if (interaction.getMessages() == null && messages != null) {
            interaction.setMessages(
                    messages.stream().map(m -> digest(m)).collect(Collectors.toList()));
        }
        if (interaction.getMessagesJson() == null && messages != null) {
            interaction.setMessagesJson(ChatMessageSerializer.messagesToJson(messages));
        }
        String slug =
                scenario != null ? slug(scenario) : UNSCOPED_PREFIX + shortFingerprint(fingerprint);
        synchronized (recordLock) {
            ScenarioState state =
                    scenarios.computeIfAbsent(slug, k -> initScenario(slug, scenario));
            synchronized (state) {
                state.file.getRecords().add(interaction);
                persist(state);
            }
        }
        log.info("[e2e-record] scenario={} fingerprint={} 已追加金样 → {}", scenario, fingerprint,
                slug + ".json");
    }

    private static E2eRecordedInteraction.MessageDigest digest(ChatMessage message) {
        E2eRecordedInteraction.MessageDigest d = new E2eRecordedInteraction.MessageDigest();
        d.setRole(message.type().name());
        d.setText(E2eLlmFingerprints.messageText(message));
        return d;
    }

    private static String shortFingerprint(String fingerprint) {
        return fingerprint == null ? "null"
                : fingerprint.substring(0, Math.min(12, fingerprint.length()));
    }

    private ScenarioState initScenario(String slug, String scenario) {
        ScenarioState state = new ScenarioState();
        state.path = fixturesDir.resolve(slug + ".json");
        state.file = new E2eLlmFixtureFile();
        state.file.setScenario(scenario != null ? scenario : slug);
        state.file.setRecords(new ArrayList<>());
        return state;
    }

    /** 懒加载场景文件；文件缺失抛快速失败异常（replay 不允许静默回源） */
    private ScenarioState loadScenario(String scenario) {
        return scenarios.computeIfAbsent(slug(scenario), slug -> {
            Path path = fixturesDir.resolve(slug + ".json");
            if (!Files.exists(path)) {
                throw missing(scenario, null,
                        String.format(
                                "场景文件不存在：%s（提示：验收部署需用 %s 指向金样目录；" + "缺失场景用 record 模式补录，请求头携带 %s）",
                                path, "s2.e2e.llm.fixtures-dir", E2eScenarioContext.HEADER));
            }
            return readScenarioFile(path, scenario);
        });
    }

    private void loadAllScenarioFiles() {
        if (allFilesLoaded) {
            return;
        }
        synchronized (recordLock) {
            if (allFilesLoaded) {
                return;
            }
            if (!Files.isDirectory(fixturesDir)) {
                allFilesLoaded = true;
                return;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(fixturesDir, "*.json")) {
                for (Path path : stream) {
                    String name = path.getFileName().toString();
                    String slug = name.substring(0, name.length() - ".json".length());
                    scenarios.computeIfAbsent(slug, k -> readScenarioFile(path, slug));
                }
            } catch (IOException e) {
                log.warn("[e2e-replay] 扫描金样目录失败：{}", fixturesDir, e);
            }
            allFilesLoaded = true;
        }
    }

    private ScenarioState readScenarioFile(Path path, String scenario) {
        ScenarioState state = new ScenarioState();
        state.path = path;
        state.file = new E2eLlmFixtureFile();
        state.file.setScenario(scenario);
        state.file.setRecords(new ArrayList<>());
        try {
            if (Files.isRegularFile(path)) {
                E2eLlmFixtureFile loaded =
                        mapper.readValue(Files.readAllBytes(path), E2eLlmFixtureFile.class);
                if (loaded != null) {
                    state.file = loaded;
                    if (state.file.getRecords() == null) {
                        state.file.setRecords(new ArrayList<>());
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(
                    "[e2e-replay] 金样文件解析失败：" + path + "（" + e.getMessage() + "）", e);
        }
        return state;
    }

    private void persist(ScenarioState state) {
        try {
            Files.createDirectories(fixturesDir);
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(redact(state.file)).getBytes(StandardCharsets.UTF_8);
            Path tmp = state.path.resolveSibling(state.path.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, state.path, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "[e2e-record] 金样落盘失败：" + state.path + "（" + e.getMessage() + "）", e);
        }
    }

    private static int indexOfFingerprint(List<E2eRecordedInteraction> records, String fingerprint,
            int from) {
        for (int i = Math.max(from, 0); i < records.size(); i++) {
            if (fingerprint != null && fingerprint.equals(records.get(i).getFingerprint())) {
                return i;
            }
        }
        return -1;
    }

    private static String fingerprintsSummary(List<E2eRecordedInteraction> records, int from) {
        return records.stream().skip(Math.max(from, 0)).limit(8)
                .map(r -> String.valueOf(r.getFingerprint())).collect(Collectors.joining(", "));
    }

    private E2eReplayMissingException missing(String scenario, String fingerprint, String detail) {
        String where = String.format("scenario=%s fingerprint=%s fixturesDir=%s", scenario,
                fingerprint, fixturesDir);
        return new E2eReplayMissingException(String.format(
                "[e2e-replay] 金样未命中，快速失败（禁止静默回源真实大模型）。%s。%s。提示：缺失场景请在 record "
                        + "模式跑一轮补齐（请求头携带 %s），随后重新以 replay 验收。",
                where, detail, E2eScenarioContext.HEADER), scenario, fingerprint);
    }

    /** 场景名 → 文件名 slug：保留中英文/数字/._-，其余折叠为 '-' */
    public static String slug(String scenario) {
        String cleaned = SLUG_UNSAFE.matcher(scenario.trim()).replaceAll("-");
        cleaned = SLUG_REPEATS.matcher(cleaned).replaceAll("-");
        cleaned = cleaned.replaceAll("^-+|-+$", "");
        if (cleaned.length() > SLUG_MAX_LEN) {
            cleaned = cleaned.substring(0, SLUG_MAX_LEN);
        }
        return cleaned.isEmpty() ? "default" : cleaned;
    }

    /** 敏感信息脱敏（OpenAI 风格 key、Bearer token、apiKey 字段值） */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = SENSITIVE_OPENAI_KEY.matcher(text).replaceAll(REDACTED);
        out = SENSITIVE_BEARER.matcher(out).replaceAll("Bearer " + REDACTED);
        out = SENSITIVE_API_KEY_FIELD.matcher(out).replaceAll("$1" + REDACTED + "$2");
        return out;
    }

    private E2eLlmFixtureFile redact(E2eLlmFixtureFile file) {
        try {
            String json = mapper.writeValueAsString(file);
            return mapper.readValue(redact(json), E2eLlmFixtureFile.class);
        } catch (IOException e) {
            log.warn("[e2e-record] 金样脱敏轮转失败，按原文落盘", e);
            return file;
        }
    }

    /** 场景状态：文件 + 消费游标（replay 顺序推进，支持整轮重放） */
    private static class ScenarioState {
        Path path;
        E2eLlmFixtureFile file;
        int cursor;
    }
}
