package com.tomatolive.tracking;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class TrackingRedisConfig {

    @Bean
    public RedisMessageListenerContainer trackingRedisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            TrackingRedisListener trackingRedisListener
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(trackingRedisListener, new ChannelTopic(TrackingPublisher.TRACKING_CHANNEL));
        return container;
    }
}
