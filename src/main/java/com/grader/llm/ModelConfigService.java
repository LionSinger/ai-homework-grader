package com.grader.llm;

import com.grader.config.GraderProperties;
import com.grader.model.entity.ModelConfigEntity;
import com.grader.repository.ModelConfigRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * 模型配置服务：application.yml 默认值 + 页面保存的 DB 覆盖值。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelConfigService {

    private static final long SINGLETON_ID = 1L;

    private final GraderProperties properties;
    private final ModelConfigRepository repository;

    /** 解析当前生效配置：DB 单行配置优先，缺失字段回退 yml 默认值 */
    public ResolvedModelConfig resolve() {
        GraderProperties.Model defaults = properties.getModel();
        ModelConfigEntity saved = repository.findById(SINGLETON_ID).orElse(null);
        String protocol = firstNonBlank(saved == null ? null : saved.getProtocol(), defaults.getProtocol(), "DASHSCOPE")
                .toUpperCase();
        String baseUrl = firstNonBlank(saved == null ? null : saved.getBaseUrl(), defaults.getBaseUrl(), "");
        String apiKey = firstNonBlank(saved == null ? null : saved.getApiKey(), defaults.getApiKey(), "");
        String model = firstNonBlank(saved == null ? null : saved.getModel(), defaults.getModel(), "");
        String locationModel = firstNonBlank(saved == null ? null : saved.getLocationModel(), defaults.getLocationModel(), "");
        double temperature = saved != null && saved.getTemperature() != null
                ? saved.getTemperature() : defaults.getTemperature();
        int maxTokens = saved != null && saved.getMaxTokens() != null
                ? saved.getMaxTokens() : defaults.getMaxTokens();
        boolean thinking = saved != null && saved.getThinking() != null
                ? saved.getThinking() : defaults.isThinking();
        double inputPrice = saved != null && saved.getInputPricePerMillion() != null
                ? saved.getInputPricePerMillion() : defaults.getInputPricePerMillion();
        double outputPrice = saved != null && saved.getOutputPricePerMillion() != null
                ? saved.getOutputPricePerMillion() : defaults.getOutputPricePerMillion();
        return new ResolvedModelConfig(protocol, baseUrl, apiKey, model, locationModel, temperature, maxTokens,
                thinking, inputPrice, outputPrice,
                defaults.getConnectTimeoutSeconds(), defaults.getReadTimeoutSeconds());
    }

    /**
     * 保存页面配置。apiKey 留空表示保持原有 key 不变（页面只回显掩码，不会回传明文）。
     */
    public ResolvedModelConfig save(String protocol, String baseUrl, String apiKey, String model,
                                    String locationModel, Double temperature, Integer maxTokens, Boolean thinking,
                                    Double inputPricePerMillion, Double outputPricePerMillion) {
        ModelConfigEntity entity = repository.findById(SINGLETON_ID).orElseGet(() -> {
            ModelConfigEntity e = new ModelConfigEntity();
            e.setId(SINGLETON_ID);
            return e;
        });
        if (StringUtils.isNotBlank(protocol)) {
            String p = protocol.trim().toUpperCase();
            if (!"DASHSCOPE".equals(p) && !"OPENAI".equals(p)) {
                throw new IllegalArgumentException("protocol 仅支持 DASHSCOPE 或 OPENAI");
            }
            entity.setProtocol(p);
        }
        if (baseUrl != null) {
            entity.setBaseUrl(baseUrl.trim());
        }
        if (StringUtils.isNotBlank(apiKey)) {
            entity.setApiKey(apiKey.trim());
        }
        if (model != null) {
            entity.setModel(model.trim());
        }
        if (locationModel != null) {
            entity.setLocationModel(locationModel.trim());
        }
        if (temperature != null) {
            if (temperature < 0 || temperature > 2) {
                throw new IllegalArgumentException("temperature 取值范围 0～2");
            }
            entity.setTemperature(temperature);
        }
        if (maxTokens != null) {
            if (maxTokens < 256 || maxTokens > 200000) {
                throw new IllegalArgumentException("maxTokens 取值范围 256～200000");
            }
            entity.setMaxTokens(maxTokens);
        }
        if (thinking != null) {
            entity.setThinking(thinking);
        }
        if (inputPricePerMillion != null) {
            if (inputPricePerMillion < 0) {
                throw new IllegalArgumentException("输入 token 单价不能为负数");
            }
            entity.setInputPricePerMillion(inputPricePerMillion);
        }
        if (outputPricePerMillion != null) {
            if (outputPricePerMillion < 0) {
                throw new IllegalArgumentException("输出 token 单价不能为负数");
            }
            entity.setOutputPricePerMillion(outputPricePerMillion);
        }
        repository.save(entity);
        log.info("[模型配置] 已更新：protocol={}, baseUrl={}, model={}, locationModel={}, thinking={}, inputPrice={}, outputPrice={}",
                entity.getProtocol(), entity.getBaseUrl(), entity.getModel(), entity.getLocationModel(),
                entity.getThinking(), entity.getInputPricePerMillion(), entity.getOutputPricePerMillion());
        return resolve();
    }

    private static String firstNonBlank(String a, String b, String fallback) {
        if (StringUtils.isNotBlank(a)) {
            return a.trim();
        }
        if (StringUtils.isNotBlank(b)) {
            return b.trim();
        }
        return fallback;
    }
}
