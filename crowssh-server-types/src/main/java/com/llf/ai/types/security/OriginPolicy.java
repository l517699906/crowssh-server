package com.llf.ai.types.security;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Shared CORS and WebSocket origin validator.
 */
public final class OriginPolicy {

    private static final Set<String> TAURI_APP_ORIGINS = Set.of(
            "tauri://localhost",
            "http://tauri.localhost",
            "https://tauri.localhost"
    );

    private OriginPolicy() {
    }

    public static List<String> validateAllowedOrigins(String configuredOrigins, boolean production) {
        List<String> origins = Arrays.stream((configuredOrigins == null ? "" : configuredOrigins).split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
        if (origins.isEmpty()) {
            throw new IllegalArgumentException("crowssh.security.allowed-origins 不能为空");
        }
        for (String origin : origins) {
            if (origin.contains("*")) {
                throw new IllegalArgumentException("CORS 来源禁止使用通配符: " + origin);
            }
            URI uri;
            try {
                uri = URI.create(origin);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("CORS 来源格式无效: " + origin, exception);
            }
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || (uri.getPath() != null && !uri.getPath().isEmpty())) {
                throw new IllegalArgumentException("CORS 来源必须是无路径的完整 origin: " + origin);
            }
            boolean secureWebOrigin = "https".equalsIgnoreCase(uri.getScheme());
            boolean tauriAppOrigin = TAURI_APP_ORIGINS.contains(origin);
            boolean developmentLoopback = !production
                    && "http".equalsIgnoreCase(uri.getScheme())
                    && isLoopbackHost(uri.getHost());
            if (!secureWebOrigin && !tauriAppOrigin && !developmentLoopback) {
                throw new IllegalArgumentException("CORS 来源不符合当前环境安全策略: " + origin);
            }
        }
        return origins;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equalsIgnoreCase(host)
                || "[::1]".equalsIgnoreCase(host)
                || "::1".equalsIgnoreCase(host);
    }
}
