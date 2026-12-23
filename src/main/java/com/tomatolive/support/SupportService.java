package com.tomatolive.support;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SupportService {

    private final SupportToolsService toolsService;
    private final DelayClassifierService delayClassifierService;
    private final AiAnswerGenerator answerGenerator;

    public SupportService(
            SupportToolsService toolsService,
            DelayClassifierService delayClassifierService,
            AiAnswerGenerator answerGenerator
    ) {
        this.toolsService = toolsService;
        this.delayClassifierService = delayClassifierService;
        this.answerGenerator = answerGenerator;
    }

    @Transactional(readOnly = true)
    public SupportAskResponse ask(String customerId, SupportAskRequest request) {
        SupportOrderContext context = toolsService.buildContext(request.orderId(), customerId);
        DelayReason delayReason = delayClassifierService.classify(context);
        String answer = answerGenerator.generateAnswer(context, delayReason, request.question());

        return new SupportAskResponse(
                answer,
                context.order().getId(),
                delayReason,
                context.order().getStatus()
        );
    }
}
