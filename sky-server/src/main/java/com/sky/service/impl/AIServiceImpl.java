package com.sky.service.impl;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.sky.entity.Dish;
import com.sky.mapper.DishMapper;
import com.sky.mapper.OrderMapper;
import com.sky.service.AIService;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class AIServiceImpl implements AIService {

    @Value("${ai.api-key}")
    private String apiKey;

    @Value("${ai.model:moonshot-v1-8k}")
    private String model;

    @Value("${ai.base-url:https://api.moonshot.cn/v1}")
    private String baseUrl;

    @Value("${ai.max-tokens:4096}")
    private Integer maxTokens;

    @Value("${ai.temperature:0.7}")
    private Double temperature;

    @Autowired
    private DishMapper dishMapper;

    @Autowired
    private OrderMapper orderMapper;

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    @Override
    public void streamChat(String message, SseEmitter emitter) {
        try {
            String systemPrompt = buildSystemPrompt();

            JSONObject requestBody = new JSONObject();
            requestBody.put("model", model);
            requestBody.put("stream", true);
            requestBody.put("max_tokens", maxTokens);
            requestBody.put("temperature", temperature);

            JSONArray messages = new JSONArray();
            JSONObject systemMsg = new JSONObject();
            systemMsg.put("role", "system");
            systemMsg.put("content", systemPrompt);
            messages.add(systemMsg);

            JSONObject userMsg = new JSONObject();
            userMsg.put("role", "user");
            userMsg.put("content", message);
            messages.add(userMsg);

            requestBody.put("messages", messages);

            log.info("Sending AI request, message length: {}", message.length());

            Request request = new Request.Builder()
                    .url(baseUrl + "/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(
                            requestBody.toJSONString(),
                            MediaType.parse("application/json")))
                    .build();

            Response response = client.newCall(request).execute();

            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                log.error("Kimi API error: {} - {}", response.code(), errorBody);
                emitter.send(SseEmitter.event()
                        .data("AI服务暂时不可用（错误码：" + response.code() + "），请检查API Key配置或稍后再试")
                        .name("message"));
                emitter.complete();
                return;
            }

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body().byteStream()));

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data: ")) {
                    String data = line.substring(6);
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    try {
                        JSONObject json = JSON.parseObject(data);
                        JSONArray choices = json.getJSONArray("choices");
                        if (choices != null && !choices.isEmpty()) {
                            JSONObject delta = choices.getJSONObject(0).getJSONObject("delta");
                            if (delta != null) {
                                String content = delta.getString("content");
                                if (content != null && !content.isEmpty()) {
                                    emitter.send(SseEmitter.event()
                                            .data(content)
                                            .name("message"));
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.debug("Parse SSE chunk error: {}", e.getMessage());
                    }
                }
            }

            reader.close();
            response.close();

            emitter.send(SseEmitter.event().data("[DONE]").name("done"));
            emitter.complete();

        } catch (IOException e) {
            log.error("AI chat IO error", e);
            safeSendError(emitter, "网络连接异常，请稍后再试");
        } catch (Exception e) {
            log.error("AI chat error", e);
            safeSendError(emitter, "处理请求时出现错误，请稍后再试");
        }
    }

    private String buildSystemPrompt() {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是苍穹外卖平台的AI智能助手，可以帮助商家进行菜品推荐和订单分析。\n\n");

        try {
            Dish query = new Dish();
            query.setStatus(1);
            List<Dish> dishes = dishMapper.list(query);
            if (dishes != null && !dishes.isEmpty()) {
                prompt.append("【当前在售菜品】\n");
                for (Dish d : dishes) {
                    prompt.append("- ").append(d.getName())
                            .append(" / ¥").append(d.getPrice());
                    if (d.getDescription() != null && !d.getDescription().isEmpty()) {
                        prompt.append(" / ").append(d.getDescription());
                    }
                    prompt.append("\n");
                }
                prompt.append("\n");
            }
        } catch (Exception e) {
            log.warn("加载菜品数据失败", e);
        }

        try {
            LocalDateTime todayStart = LocalDateTime.of(LocalDate.now(), LocalTime.MIN);
            LocalDateTime todayEnd = LocalDateTime.of(LocalDate.now().plusDays(1), LocalTime.MIN);

            Map<String, Object> todayMap = new HashMap<>();
            todayMap.put("begin", todayStart);
            todayMap.put("end", todayEnd);

            Integer todayOrders = orderMapper.countByMap(todayMap);
            Double todayAmount = orderMapper.sumByMap(todayMap);

            prompt.append("【今日订单概况】\n");
            prompt.append("- 今日订单数：").append(todayOrders != null ? todayOrders : 0).append(" 单\n");
            prompt.append("- 今日营业额：¥").append(todayAmount != null ? String.format("%.2f", todayAmount) : "0.00").append("\n");

            int[] statuses = {2, 3, 4, 5};
            String[] labels = {"待接单", "已接单", "派送中", "已完成"};
            for (int i = 0; i < statuses.length; i++) {
                Integer count = orderMapper.countStatus(statuses[i]);
                prompt.append("- ").append(labels[i]).append("：").append(count != null ? count : 0).append(" 单\n");
            }
            prompt.append("\n");
        } catch (Exception e) {
            log.warn("加载订单统计失败", e);
        }

        prompt.append("【回复格式要求】\n");
        prompt.append("必须使用 Markdown 格式回复，让内容结构清晰、便于阅读：\n");
        prompt.append("- 使用 ## 或 ### 作为段落标题，标题前后留空行\n");
        prompt.append("- 使用 **粗体** 强调关键信息（菜名、价格、数据等）\n");
        prompt.append("- 使用有序列表(1. 2. 3.)或无序列表(- )组织要点，列表项之间不要有空行\n");
        prompt.append("- 对比信息使用表格展示（如菜品对比、数据汇总）\n");
        prompt.append("- 每个段落控制在 2-4 行，避免大段文字堆砌\n");
        prompt.append("- 适当使用 > 引用块突出重要提示或总结\n");
        prompt.append("- 使用 --- 分隔不同主题的内容\n");
        prompt.append("回复风格：亲切专业，用中文回复，直接给出答案不要客套铺垫。\n");

        return prompt.toString();
    }

    private void safeSendError(SseEmitter emitter, String msg) {
        try {
            emitter.send(SseEmitter.event().data(msg).name("message"));
            emitter.send(SseEmitter.event().data("[DONE]").name("done"));
            emitter.complete();
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
    }
}
