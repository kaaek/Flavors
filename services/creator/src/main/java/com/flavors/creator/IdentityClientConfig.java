package com.flavors.creator;

import com.flavors.contracts.internal.v1.InternalUsersV1;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class IdentityClientConfig {

    @Bean
    RestClient identityRestClient(@Value("${flavors.identity.base-url}") String baseUrl,
                                  @Value("${flavors.identity.internal-key}") String internalKey) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().requestFactory(requests).baseUrl(baseUrl)
                .defaultHeader(InternalUsersV1.KEY_HEADER, internalKey).build();
    }
}
