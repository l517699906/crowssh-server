package com.llf.ai.trigger.http;

import com.llf.ai.api.dto.*;
import com.llf.ai.api.response.Response;
import com.llf.ai.domain.ssh.adapter.port.TerminalSessionEntity;
import com.llf.ai.domain.ssh.service.ISshTerminalService;
import com.llf.ai.types.enums.ResponseCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.security.Principal;

/**
 * SSH终端操作 HTTP 控制器
 * 提供终端会话的打开、原始I/O读写、大小调整、关闭等能力
 *
 * @author llf
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ssh/terminal")
public class SshTerminalController {

    @Resource
    private ISshTerminalService sshTerminalDomainService;

    @RequestMapping(value = "open", method = RequestMethod.POST)
    public Response<TerminalOpenResponseDTO> openTerminal(
            @RequestBody TerminalOpenRequestDTO requestDTO,
            Principal principal
    ) {
        try {
            log.info("打开终端会话 connectionId={}", requestDTO.getConnectionId());

            int cols = requestDTO.getCols() != null ? requestDTO.getCols() : 120;
            int rows = requestDTO.getRows() != null ? requestDTO.getRows() : 24;

            TerminalSessionEntity entity = sshTerminalDomainService.openTerminal(
                    principal.getName(), requestDTO.getConnectionId(), cols, rows);

            // 等待 MOTD 积累完后 drain 缓冲区，作为 initialOutput 返回
            // 这样前端不依赖轮询获取初始输出，避免时序问题导致"有时显示有时不显示"
            String initialOutput = waitForInitialOutput(
                    principal.getName(), entity.getSessionId(), 2000);

            TerminalOpenResponseDTO response = TerminalOpenResponseDTO.builder()
                    .sessionId(entity.getSessionId())
                    .connectionId(entity.getConnectionId())
                    .initialOutput(initialOutput)
                    .build();

            return Response.<TerminalOpenResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(response)
                    .build();
        } catch (IllegalStateException | IllegalArgumentException e) {
            log.warn("打开终端会话参数错误: {}", e.getMessage());
            return Response.<TerminalOpenResponseDTO>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("打开终端会话失败", e);
            return Response.<TerminalOpenResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("打开终端失败，请检查连接状态后重试")
                    .build();
        }
    }

    /**
     * 等待并收集 Shell 初始输出（Last login + MOTD + prompt）
     * openTerminal 已等首数据，这里仅直接读取缓冲区，避免额外固定休眠增加首屏延迟。
     * 不做换行符转换，xterm.js 自己处理 \r 和 \n
     */
    private String waitForInitialOutput(String ownerId, String sessionId, long timeoutMs) {
        String output = sshTerminalDomainService.readTerminal(ownerId, sessionId);
        return output != null ? output : "";
    }

    @RequestMapping(value = "exec", method = RequestMethod.POST)
    public Response<TerminalExecResponseDTO> execCommand(
            @RequestBody TerminalExecRequestDTO requestDTO,
            Principal principal
    ) {
        try {
            String output = sshTerminalDomainService.executeCommand(
                    principal.getName(), requestDTO.getSessionId(), requestDTO.getCommand());

            TerminalExecResponseDTO response = TerminalExecResponseDTO.builder()
                    .output(output)
                    .build();

            return Response.<TerminalExecResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(response)
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("执行命令参数错误: {}", e.getMessage());
            return Response.<TerminalExecResponseDTO>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("执行命令失败 sessionId={}", requestDTO.getSessionId(), e);
            return Response.<TerminalExecResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("执行命令失败，请稍后重试")
                    .build();
        }
    }

    @RequestMapping(value = "write", method = RequestMethod.POST)
    public Response<Void> writeToTerminal(
            @RequestBody TerminalWriteRequestDTO requestDTO,
            Principal principal
    ) {
        try {
            sshTerminalDomainService.writeTerminal(
                    principal.getName(), requestDTO.getSessionId(), requestDTO.getInput());
            return Response.<Void>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("写入终端参数错误: {}", e.getMessage());
            return Response.<Void>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("写入终端失败 sessionId={}", requestDTO.getSessionId(), e);
            return Response.<Void>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("写入终端失败，请检查会话状态")
                    .build();
        }
    }

    @RequestMapping(value = "read", method = RequestMethod.GET)
    public Response<TerminalReadResponseDTO> readFromTerminal(
            @RequestParam("sessionId") String sessionId,
            Principal principal
    ) {
        try {
            String output = sshTerminalDomainService.readTerminal(principal.getName(), sessionId);
            TerminalReadResponseDTO response = TerminalReadResponseDTO.builder()
                    .output(output != null ? output : "")
                    .build();
            return Response.<TerminalReadResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(response)
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("读取终端参数错误: {}", e.getMessage());
            return Response.<TerminalReadResponseDTO>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("读取终端失败 sessionId={}", sessionId, e);
            return Response.<TerminalReadResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("读取终端失败，请检查会话状态")
                    .build();
        }
    }

    @RequestMapping(value = "resize", method = RequestMethod.POST)
    public Response<Void> resizeTerminal(
            @RequestBody TerminalResizeRequestDTO requestDTO,
            Principal principal
    ) {
        try {
            if (requestDTO == null || requestDTO.getCols() == null || requestDTO.getRows() == null) {
                throw new IllegalArgumentException("终端尺寸不能为空");
            }
            int cols = requestDTO.getCols();
            int rows = requestDTO.getRows();
            if (cols < 1 || cols > 1000 || rows < 1 || rows > 500) {
                throw new IllegalArgumentException("终端尺寸超出允许范围");
            }
            sshTerminalDomainService.resizeTerminal(
                    principal.getName(), requestDTO.getSessionId(), cols, rows);

            return Response.<Void>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("调整终端大小参数错误 sessionId={} error={}",
                    requestDTO == null ? null : requestDTO.getSessionId(), e.getMessage());
            return Response.<Void>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("调整终端大小失败 sessionId={}",
                    requestDTO == null ? null : requestDTO.getSessionId(), e);
            return Response.<Void>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("调整终端大小失败，请检查会话状态")
                    .build();
        }
    }

    @RequestMapping(value = "close", method = RequestMethod.POST)
    public Response<Void> closeTerminal(@RequestParam("sessionId") String sessionId,
                                        Principal principal) {
        try {
            log.info("关闭终端会话 sessionId={}", sessionId);
            sshTerminalDomainService.closeTerminal(principal.getName(), sessionId);

            return Response.<Void>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .build();
        } catch (IllegalArgumentException e) {
            return Response.<Void>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("关闭终端会话失败 sessionId={}", sessionId, e);
            return Response.<Void>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("关闭终端会话失败，请稍后重试")
                    .build();
        }
    }

    @RequestMapping(value = "cwd", method = RequestMethod.POST)
    public Response<Void> updateWorkingDirectory(
            @RequestBody TerminalCwdRequestDTO requestDTO,
            Principal principal
    ) {
        try {
            if (requestDTO == null || requestDTO.getSessionId() == null || requestDTO.getSessionId().isBlank()) {
                throw new IllegalArgumentException("终端会话ID不能为空");
            }
            sshTerminalDomainService.updateWorkingDirectory(
                    principal.getName(), requestDTO.getSessionId(), requestDTO.getCwd());
            return Response.<Void>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            log.warn("同步终端工作目录参数错误 sessionId={} error={}",
                    requestDTO == null ? null : requestDTO.getSessionId(), e.getMessage());
            return Response.<Void>builder()
                    .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                    .info(e.getMessage())
                    .build();
        } catch (Exception e) {
            log.error("同步终端工作目录失败 sessionId={}",
                    requestDTO == null ? null : requestDTO.getSessionId(), e);
            return Response.<Void>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info("同步工作目录失败，请稍后重试")
                    .build();
        }
    }

}
