package com.tencent.supersonic.common.e2e;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

/**
 * 金样文件根对象：{@code <fixturesDir>/<scenario>.json}。
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class E2eLlmFixtureFile {

    private String scenario;

    private String description;

    private List<E2eRecordedInteraction> records;
}
