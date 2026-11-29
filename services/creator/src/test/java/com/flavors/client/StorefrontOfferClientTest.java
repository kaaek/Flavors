package com.flavors.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

class StorefrontOfferClientTest {
    @Test
    void forwardsInternalKeyAndPreservesPublicContract() {
        var builder = RestClient.builder().baseUrl("http://offer.local")
                .defaultHeader(InternalOffersV1.KEY_HEADER, "test-key");
        var mock = MockRestServiceServer.bindTo(builder).build();
        mock.expect(requestTo(URI.create("http://offer.local/internal/offers/v1/storefront/7")))
                .andExpect(header(InternalOffersV1.KEY_HEADER, "test-key"))
                .andRespond(withSuccess("""
                        {"offers":[{"id":42,"restaurant":"Burger House","discountPercent":20,
                        "expiresOn":"2030-02-01","validDays":["FRIDAY"],"validFrom":"12:00",
                        "validTo":"15:30","minPurchaseCents":2000,"perPersonLimit":1,
                        "branches":[{"name":"Hamra","location":"Beirut"}]}]}
                        """, MediaType.APPLICATION_JSON));
        var result = new StorefrontOfferClient(builder.build(), true).listLiveForCreator(7);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().branches().getFirst().name()).isEqualTo("Hamra");
        assertThat(result.getFirst().discountPercent()).isEqualTo(20);
        mock.verify();
    }

    @Test
    void emptyListIsNotUnavailable() {
        var builder = RestClient.builder().baseUrl("http://offer.local");
        var mock = MockRestServiceServer.bindTo(builder).build();
        mock.expect(requestTo("http://offer.local/internal/offers/v1/storefront/7"))
                .andRespond(withSuccess("{\"offers\":[]}", MediaType.APPLICATION_JSON));
        assertThat(new StorefrontOfferClient(builder.build(), true).listLiveForCreator(7)).isEmpty();
        mock.verify();
    }

    @Test
    void serverErrorBecomes503() {
        var builder = RestClient.builder().baseUrl("http://offer.local");
        var mock = MockRestServiceServer.bindTo(builder).build();
        mock.expect(requestTo("http://offer.local/internal/offers/v1/storefront/7"))
                .andRespond(withServerError());
        assertThatThrownBy(() -> new StorefrontOfferClient(builder.build(), true).listLiveForCreator(7))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        mock.verify();
    }

    @Test
    void missingKeyFailsClosed() {
        assertThatThrownBy(() -> new StorefrontOfferClient(RestClient.create(), false).listLiveForCreator(7))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }
}
