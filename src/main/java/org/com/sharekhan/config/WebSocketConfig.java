package org.com.sharekhan.config;

import org.com.sharekhan.ws.LtpWebSocketHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    @Autowired
    private LtpWebSocketHandler ltpWebSocketHandler;

    @Autowired
    private org.com.sharekhan.appng.AppNgStream appNgStream;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(ltpWebSocketHandler, "/ws/ltp").setAllowedOrigins("*");
        registry.addHandler(appNgStream, "/api/trades/app-ng/stream");
    }
}