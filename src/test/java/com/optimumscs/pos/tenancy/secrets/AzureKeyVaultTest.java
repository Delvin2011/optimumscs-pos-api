package com.optimumscs.pos.tenancy.secrets;

import com.azure.core.credential.AccessToken;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AZ-1: the Azure adapter with the SDK's real client, its HTTP layer answering from here (no Azure, no network): a
 * value is read; 404 is "no such secret"; any other status names the secret, the vault and the status, never a value
 * or the vault's own text; nothing secret reaches the output.
 */
@ExtendWith(OutputCaptureExtension.class)
class AzureKeyVaultTest {
    /** Not a real secret: it only has to be recognisable. */
    private static final String VALUE = "Test-Only-Value-3c9a";

    private final List<String> paths = new ArrayList<>();

    @Test
    void aValue_isRead_and404_isNone(CapturedOutput output) {
        assertThat(vault(200, "{\"value\":\"" + VALUE + "\",\"id\":\"https://kv-pos-prod-app.vault.azure.net/secrets/acme-db-password/1\"}")
                .get("acme-db-password")).contains(VALUE);
        assertThat(paths).last().asString().startsWith("/secrets/acme-db-password");
        assertThat(vault(404, "{\"error\":{\"code\":\"SecretNotFound\"}}").get("acme-db-password")).isEmpty();
        assertThat(output.getAll()).doesNotContain(VALUE);
    }

    @Test
    void otherStatuses_nameTheSecretVaultAndStatus_only(CapturedOutput output) {
        var forbidden = vault(403, "{\"error\":{\"code\":\"Forbidden\",\"message\":\"Vault-text-e81\"}}");
        assertThatThrownBy(() -> forbidden.get("acme-db-password"))
                .hasMessage("Secret 'acme-db-password' couldn't be read in Key Vault kv-pos-prod-app (HTTP 403)")
                .hasNoCause();
        assertThatThrownBy(() -> forbidden.set("acme-db-password", VALUE))
                .hasMessage("Secret 'acme-db-password' couldn't be stored in Key Vault kv-pos-prod-app (HTTP 403)")
                .hasNoCause();
        assertThat(output.getAll()).doesNotContain(VALUE).doesNotContain("Vault-text-e81");
    }

    private AzureKeyVault vault(int status, String body) {
        HttpClient http = request -> answer(request, status, body);
        var client = new SecretClientBuilder()
                .vaultUrl("https://kv-pos-prod-app.vault.azure.net")
                .credential(context -> Mono.just(new AccessToken("not-a-token", OffsetDateTime.now().plusHours(1))))
                .httpClient(http)
                .disableChallengeResourceVerification()
                .buildClient();
        return new AzureKeyVault("kv-pos-prod-app", client);
    }

    private Mono<HttpResponse> answer(HttpRequest request, int status, String body) {
        paths.add(request.getUrl().getPath());
        return Mono.just(new Answer(request, status, body.getBytes(StandardCharsets.UTF_8)));
    }

    /** A JSON answer with a status. */
    private static final class Answer extends HttpResponse {
        private final int status;
        private final byte[] body;
        private final HttpHeaders headers = new HttpHeaders().set("Content-Type", "application/json");

        Answer(HttpRequest request, int status, byte[] body) {
            super(request);
            this.status = status;
            this.body = body;
        }

        @Override
        public int getStatusCode() {
            return status;
        }

        @Override
        @Deprecated
        public String getHeaderValue(String name) {
            return headers.getValue(name);
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.just(ByteBuffer.wrap(body));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(body);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return Mono.just(new String(body, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(Charset charset) {
            return Mono.just(new String(body, charset));
        }
    }
}
