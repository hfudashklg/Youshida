package com.sky.service;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public interface AIService {
    void streamChat(String message, SseEmitter emitter);
}