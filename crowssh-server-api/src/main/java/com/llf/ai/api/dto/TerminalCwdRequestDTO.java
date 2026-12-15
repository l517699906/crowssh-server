package com.llf.ai.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 终端当前工作目录同步请求
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class TerminalCwdRequestDTO {

    /** 终端会话ID */
    private String sessionId;

    /** 当前工作目录 */
    private String cwd;

}
