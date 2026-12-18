package com.dignifi.peach;

import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

interface Publisher extends AutoCloseable {
    String send(String body);

    @Override
    default void close() {}

    static Publisher aws(String queue) {
        var client = SqsClient.builder()
                .region(Region.of(System.getenv().getOrDefault("AWS_REGION", "us-west-2")))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()).build())
                .build();
        return connect(client, queue);
    }

    static Publisher connect(SqsClient client, String queue) {
        try {
            String url = client.getQueueUrl(r -> r.queueName(queue)).queueUrl();
            return new Publisher() {
                public String send(String body) {
                    return client.sendMessage(r -> r.queueUrl(url).messageBody(body)).messageId();
                }

                public void close() {
                    client.close();
                }
            };
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }
}
