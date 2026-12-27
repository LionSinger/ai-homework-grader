package com.grader.llm;

/**
 * 生效的模型接入参数（yml 默认值被页面保存的 DB 配置覆盖后得到）。
 */
public record ResolvedModelConfig(
        String protocol,
        String baseUrl,
        String apiKey,
        String model,
        String locationModel,
        double temperature,
        int maxTokens,
        boolean thinking,
        double inputPricePerMillion,
        double outputPricePerMillion,
        int connectTimeoutSeconds,
        int readTimeoutSeconds) {

    public String effectiveLocationModel() {
        return locationModel == null || locationModel.isBlank() ? model : locationModel;
    }

    /** 脱敏 apiKey，仅用于页面/日志展示 */
    public String maskedApiKey() {
        if (apiKey == null || apiKey.isBlank()) {
            return "";
        }
        if (apiKey.length() <= 8) {
            return "****";
        }
        return apiKey.substring(0, 3) + "****" + apiKey.substring(apiKey.length() - 4);
    }
}
