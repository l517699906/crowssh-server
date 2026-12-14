package com.llf.ai.trigger.http;

import com.llf.ai.api.dto.RuntimeModelConfigDTO;
import com.llf.ai.api.dto.RuntimeModelListRequestDTO;
import com.llf.ai.api.response.Response;
import com.llf.ai.domain.agent.service.model.RuntimeChatModelService;
import com.llf.ai.types.enums.ResponseCode;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/v1/ai/runtime")
public class AiRuntimeController {

    @Resource
    private RuntimeChatModelService runtimeChatModelService;

    @PostMapping("/test")
    public Response<String> test(@RequestBody RuntimeModelConfigDTO requestDTO) {
        try {
            runtimeChatModelService.test(RuntimeModelConfigMapper.from(requestDTO));
            return Response.<String>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info("模型连接及工具结果往返正常")
                    .data("TOOL_ROUND_TRIP_OK")
                    .build();
        } catch (Exception error) {
            log.warn("客户端 AI 配置连接测试失败: exceptionType={}", error.getClass().getName());
            String failureMessage = error instanceof RuntimeChatModelService.ToolRoundTripException
                    && error.getMessage() != null
                    && !error.getMessage().isBlank()
                    ? error.getMessage()
                    : "连接或工具结果往返测试失败，请检查服务地址、调用协议、模型和 API Key";
            return Response.<String>builder()
                    .code("AI_CONFIG_ERROR")
                    .info(failureMessage)
                    .build();
        } finally {
            if (requestDTO != null) {
                requestDTO.setApiKey(null);
            }
        }
    }

    @PostMapping("/models")
    public Response<List<String>> models(@RequestBody RuntimeModelListRequestDTO requestDTO) {
        try {
            List<String> models = runtimeChatModelService.listModels(RuntimeModelConfigMapper.from(requestDTO));
            return Response.<List<String>>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info("查询成功")
                    .data(models)
                    .build();
        } catch (Exception error) {
            log.warn("客户端 AI 模型列表查询失败: exceptionType={}", error.getClass().getName());
            String safeMessage = error instanceof IllegalArgumentException
                    && error.getMessage() != null
                    && !error.getMessage().isBlank()
                    ? error.getMessage()
                    : "模型列表查询失败，请检查服务地址、协议和 API Key";
            return Response.<List<String>>builder()
                    .code("AI_MODEL_LIST_ERROR")
                    .info(safeMessage)
                    .build();
        } finally {
            if (requestDTO != null) {
                requestDTO.setApiKey(null);
            }
        }
    }
}
