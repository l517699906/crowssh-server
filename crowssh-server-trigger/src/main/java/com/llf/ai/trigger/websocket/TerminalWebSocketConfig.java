package com.llf.ai.trigger.websocket;

import com.llf.ai.types.security.OriginPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * 终端 WebSocket 原始消息通道配置。
 */
@Configuration
@EnableWebSocket
public class TerminalWebSocketConfig implements WebSocketConfigurer {

    private final TerminalWebSocketHandler handler;
    private final TerminalWebSocketHandshakeInterceptor handshakeInterceptor;
    private final String[] allowedOrigins;

    public TerminalWebSocketConfig(
            TerminalWebSocketHandler handler,
            TerminalWebSocketHandshakeInterceptor handshakeInterceptor,
            @Value("${crowssh.security.allowed-origins:tauri://localhost,http://tauri.localhost}")
            String allowedOrigins,
            Environment environment
    ) {
        this.handler = handler;
        this.handshakeInterceptor = handshakeInterceptor;
        boolean production = environment != null && environment.acceptsProfiles(Profiles.of("prod"));
        this.allowedOrigins = OriginPolicy.validateAllowedOrigins(allowedOrigins, production)
                .toArray(String[]::new);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/v1/ssh/terminal/ws")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOrigins(allowedOrigins);
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(64 * 1024);
        container.setMaxSessionIdleTimeout(45_000L);
        return container;
    }
}
