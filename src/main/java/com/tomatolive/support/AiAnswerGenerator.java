package com.tomatolive.support;

public interface AiAnswerGenerator {

    String generateAnswer(SupportOrderContext context, DelayReason delayReason, String question);
}
