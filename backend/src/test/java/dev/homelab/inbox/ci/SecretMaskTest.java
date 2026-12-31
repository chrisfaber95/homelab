package dev.homelab.inbox.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** FT-3: secrets in a CI log are hidden, and the rest stays readable. The values are made up, and split for the scanners. */
class SecretMaskTest {

    @Test
    void hidesSecretsByShapeAndByName() {
        String long20 = "abcdEFGH1234" + "abcdEFGH";
        for (String line : List.of(
                "remote: gh" + "p_" + long20 + " rejected",
                "github" + "_pat_" + long20,
                "using s" + "k-ant-" + long20,
                "Authorization: Bearer " + long20,
                "eyJ" + "hbGciOiJI." + long20 + "." + long20,
                "DATABASE_PASSWORD=" + long20,
                "  \"apiKey\": \"" + long20 + "\",",
                "client_secret: '" + long20 + "'",
                "fetching https://me:" + long20 + "@example.com/repo.git",
                "-----BEGIN RSA PRIVATE KEY-----\n" + long20 + "\n" + long20)) {
            assertThat(SecretMask.hide(line)).as(line).contains("[hidden]").doesNotContain(long20);
        }
    }

    @Test
    void leavesAnOrdinaryLogAlone() {
        String log = "FAIL src/lexer.test.ts > reads a number\nAssertionError: expected 3 to be 4\n    at lexer.ts:42:7\n"
                + "Tests 1 failed | 41 passed\nnpm error code ELIFECYCLE https://example.com:8080/docs";
        assertThat(SecretMask.hide(log)).isEqualTo(log);
    }
}
