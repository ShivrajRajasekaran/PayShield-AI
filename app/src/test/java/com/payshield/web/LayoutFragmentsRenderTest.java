package com.payshield.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.util.StringUtils;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

/** Proves the layout/component fragments parse and stay CSP-clean (no inline styles or scripts). */
class LayoutFragmentsRenderTest {

    record User(String roleLabel) {}

    /** Mirrors the getter shape of CustomerView (Task 1.6). */
    enum View {
        CREDITED;
        public String getLabel() { return "Credited"; }
        public String getTone() { return "success"; }
        public String getIcon() { return "bi-check-circle"; }
    }

    private static final SpringTemplateEngine ENGINE = new SpringTemplateEngine();
    static {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setCharacterEncoding("UTF-8");
        ENGINE.setTemplateResolver(resolver);
    }

    private static String render(String shell, User currentUser) {
        var servletContext = new MockServletContext();
        var exchange = JakartaServletWebApplication.buildApplication(servletContext)
                .buildExchange(new MockHttpServletRequest(servletContext), new MockHttpServletResponse());
        var vars = new HashMap<String, Object>();
        vars.put("shell", shell);
        vars.put("view", View.CREDITED);
        if (currentUser != null) vars.put("currentUser", currentUser);
        var html = ENGINE.process("test-layout", new WebContext(exchange, Locale.UK, vars));
        assertThat(StringUtils.countOccurrencesOf(html, "id=\"main\"")).as("single skip-link target").isOne();
        assertThat(html).contains("<div id=\"ps-live\" class=\"visually-hidden\" role=\"status\" aria-live=\"polite\"></div>");
        return html;
    }

    @Test
    void customerShellRendersAssetsSkipTargetAndComponentsWithoutInlineCode() {
        var html = render("customer", null);
        assertThat(html)
                .contains("<link rel=\"stylesheet\" href=\"/css/tokens.css\">", "<link rel=\"stylesheet\" href=\"/css/app.css\">")
                .contains("<a class=\"ps-skip-link\" href=\"#main\">", "class=\"shell-customer\"", "<title>Smoke · PayShield</title>")
                .containsPattern("id=\"main\"[^>]*>\\s*<main>")
                .contains("ps-pill--success", "bi-check-circle", "data-copy=\"SIM-123\"", "class=\"ps-empty\"")
                .doesNotContain("style=", "name=\"_csrf\"", "/logout", "admin-nav")
                .doesNotContainPattern("<script(?![^>]*\\ssrc=)");
    }

    @Test
    void adminShellRendersSidebarAndSignedInRole() {
        var html = render("admin", new User("Admin"));
        assertThat(html)
                .contains("class=\"shell-admin\"", "id=\"admin-nav\"", "action=\"/logout\"", ">Admin</span>")
                .containsPattern("id=\"main\"[^>]*>\\s*<main>")
                .doesNotContain("style=");
    }
}
