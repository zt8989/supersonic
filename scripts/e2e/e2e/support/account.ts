/**
 * E2E 专用账号引导（owner 要求：admin 留给人工测试，e2e 一律用专用账号）。
 *
 * 账号不存在则通过 /api/auth/user/register 幂等创建（已存在时后端报 user exist，忽略）。
 * 密码需以浏览器同款密文传输：前端登录/注册都用 CryptoJS AES-ECB（key = Utf8('supersonic@2024')）
 * 加密后的密码串提交，后端直接对该密文串做 PBKDF2 落库比对。CryptoJS 对该 15 字节 key 使用
 * 非标准 9 轮 AES，常规库无法复现，因此 E2E 密码固定为 '123456'，其密文为已知常量。
 */

/** 前端登录页发送的密码密文（内容为 '123456'，与浏览器逐字节一致）。 */
export const E2E_PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A==";

export interface E2EAccount {
  user: string;
  /** 明文密码（登录页输入框用的），默认 123456。 */
  password: string;
  token?: string;
}

/** 确保专用账号存在：不存在则注册（幂等），成功后返回带 token 的账号信息。 */
export async function ensureE2EAccount(
  baseUrl: string,
  user: string,
  password: string,
): Promise<E2EAccount> {
  if (password !== "123456") {
    throw new Error(
      "E2E 专用账号密码必须为 '123456'：浏览器密文为固定常量，其他密码无法在脚本侧完成 API 登录/注册。",
    );
  }
  const register = await fetch(`${baseUrl}/api/auth/user/register`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      name: user,
      password: E2E_PASSWORD_CIPHER,
      newPassword: E2E_PASSWORD_CIPHER,
      displayName: "E2E 机器人",
    }),
  }).then((r) => r.json() as Promise<{ code?: number; msg?: string }>);

  const login = await fetch(`${baseUrl}/api/auth/user/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name: user, password: E2E_PASSWORD_CIPHER }),
  }).then((r) => r.json() as Promise<{ code?: number; data?: string; msg?: string }>);

  if (login.code !== 200 || !login.data) {
    throw new Error(`E2E 账号 ${user} 登录失败：${JSON.stringify(login)}（注册结果：${JSON.stringify(register)}）`);
  }
  return { user, password, token: login.data };
}
