package com.xiaomi.eagle.ai;

/**
 * 生成版本：缓存复用的唯一判据。
 *
 * <p>为什么必须三元组：只按日期复用会让「实现换了、提示词改了、数据重灌了」的旧结果冒充新结果，
 * 从而掩盖真实模型链路问题。engineVersion 是应用实现版本（不是伪造 SDK 版本号），
 * promptVersion 是提示词版本，datasetVersion 取数据集真实版本。
 */
public record AiGenerationVersion(String engineVersion, String promptVersion, String datasetVersion) {

    public boolean matches(String engine, String prompt, String dataset) {
        return equals(new AiGenerationVersion(engine, prompt, dataset));
    }

    public int compareTo(String engine, String prompt, String dataset) {
        if (equals(new AiGenerationVersion(engine, prompt, dataset))) {
            return 0;
        }
        return -1;
    }
}
