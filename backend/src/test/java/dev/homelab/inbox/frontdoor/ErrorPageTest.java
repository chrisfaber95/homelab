package dev.homelab.inbox.frontdoor;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The pages the backend renders itself are styled inline (H-029): no stylesheet link that could point at nothing. */
class ErrorPageTest {

    @Test
    void theErrorPageIsStyledInlineAndLinksNoStylesheet() {
        String html = ErrorPage.html("fout", "<p>The frontend isn't built (frontend/dist is missing).</p>");
        assertThat(html).contains("<style>").contains(".top{").contains("main{");
        assertThat(html).doesNotContain("rel=\"stylesheet\"").doesNotContain("/static/");
        assertThat(html).contains("<header class=\"top\">").contains("<main class=\"narrow\">");
    }
}
