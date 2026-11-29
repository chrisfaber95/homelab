package dev.homelab.inbox.frontdoor;

/** {@code page()} of {@code server.py}: the little HTML page of a refused form; every real page is TypeScript. */
public final class ErrorPage {

    /**
     * The pages the backend renders itself carry their own small style (H-029): the stylesheet of the page is built by
     * the frontend under a hashed name, so there is no fixed file to link. Same tokens as {@code _tokens.scss}.
     */
    static final String STYLE = "<style>:root{color-scheme:dark}"
            + "body{margin:0;min-height:100vh;background:#04070c;color:#eef3fa;"
            + "font:400 16px/1.5 \"Space Grotesk\",system-ui,\"Segoe UI\",sans-serif}"
            + "a{color:#8cc4ff}"
            + ".top{max-width:1240px;margin:0 auto;padding:18px 20px 0;border-bottom:1px solid rgba(140,180,255,.1)}"
            + ".mark{display:inline-block;font:500 14px/1 \"JetBrains Mono\",ui-monospace,Consolas,monospace;"
            + "letter-spacing:.16em;text-transform:uppercase;color:#eef3fa;text-decoration:none;padding:8px 0 15px}"
            + "main{max-width:780px;margin:0 auto;padding:28px 20px 80px}</style>";

    private ErrorPage() {}

    public static String html(String title, String body) {
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" "
                + "content=\"width=device-width, initial-scale=1\"><title>" + escape(title) + "</title>"
                + "<meta name=\"color-scheme\" content=\"dark\"><meta name=\"theme-color\" content=\"#04070c\">"
                + STYLE + "</head><body>"
                + "<header class=\"top\"><a class=\"mark\" href=\"/\">homelab</a></header><main class=\"narrow\">"
                + body + "</main></body></html>";
    }

    public static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#x27;");
    }
}
