package com.grader.controller;

import com.grader.common.ApiResult;
import com.grader.llm.ModelConfigService;
import com.grader.llm.ResolvedModelConfig;
import com.grader.model.dto.ModelSettingsRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型配置接口（页面可视化配置：DashScope 原生 / OpenAI 兼容，保存后即时生效）。
 */
@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class SettingsController {

    private final ModelConfigService modelConfigService;

    @GetMapping("/model")
    public ApiResult<Map<String, Object>> getModel() {
        return ApiResult.ok(view(modelConfigService.resolve()));
    }

    @PostMapping("/model")
    public ApiResult<Map<String, Object>> saveModel(@RequestBody ModelSettingsRequest request) {
        ResolvedModelConfig saved = modelConfigService.save(request.getProtocol(), request.getBaseUrl(),
                request.getApiKey(), request.getModel(), request.getLocationModel(),
                request.getTemperature(), request.getMaxTokens(), request.getThinking(),
                request.getInputPricePerMillion(), request.getOutputPricePerMillion());
        return ApiResult.ok(view(saved));
    }

    private Map<String, Object> view(ResolvedModelConfig config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocol", config.protocol());
        out.put("baseUrl", config.baseUrl());
        out.put("apiKeyMasked", config.maskedApiKey());
        out.put("hasApiKey", config.apiKey() != null && !config.apiKey().isBlank());
        out.put("model", config.model());
        out.put("locationModel", config.locationModel());
        out.put("temperature", config.temperature());
        out.put("maxTokens", config.maxTokens());
        out.put("thinking", config.thinking());
        out.put("inputPricePerMillion", config.inputPricePerMillion());
        out.put("outputPricePerMillion", config.outputPricePerMillion());
        out.put("readTimeoutSeconds", config.readTimeoutSeconds());
        return out;
    }
}
