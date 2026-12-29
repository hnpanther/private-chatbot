package com.hnp.privatechatbot.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.MultiValueMap;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Set;

/**
 * Returns an administrator to the same search and page after an action on a list row.
 *
 * <p>{@code app.js} adds the current query string to each form as {@code listState}. Only the known filter
 * names are copied to the redirect, and the target path always comes from the controller.
 */
@Configuration
public class ListStateInterceptor implements HandlerInterceptor, WebMvcConfigurer {

    private static final Set<String> LISTS = Set.of("redirect:/admin/users", "redirect:/admin/documents",
            "redirect:/admin/chatbots", "redirect:/admin/departments", "redirect:/admin/api-keys",
            "redirect:/admin/roles", "redirect:/admin/reports", "redirect:/admin/access");
    private static final Set<String> FILTERS = Set.of("q", "page", "state", "botId", "view");
    private static final int MAX_LENGTH = 2000;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/admin/**");
    }

    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler,
                           ModelAndView view) {
        if (view == null || view.getViewName() == null) return;
        // The access page adds the tab that shows the result, for example "redirect:/admin/access?view=members".
        String[] redirect = view.getViewName().split("\\?view=", 2);
        if (!LISTS.contains(redirect[0])) return;
        String state = request.getParameter("listState");
        if (state == null || !state.startsWith("?") || state.length() > MAX_LENGTH) {
            return;
        }
        UriComponentsBuilder target = UriComponentsBuilder.newInstance();
        MultiValueMap<String, String> given;
        try {
            given = UriComponentsBuilder.newInstance().query(state.substring(1)).build().getQueryParams();
            // The search of another tab does not fit the tab with the result.
            if (redirect.length == 2 && !redirect[1].equals(given.getFirst("view"))) return;
            FILTERS.stream().sorted().forEach(name -> {
                String value = given.getFirst(name);
                if (value != null && !value.isBlank()) {
                    // Decoded and encoded again, so the redirect never contains raw request text.
                    target.queryParam(name, org.springframework.web.util.UriUtils.encode(
                            java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8),
                            java.nio.charset.StandardCharsets.UTF_8));
                }
            });
        } catch (IllegalArgumentException malformed) {
            return;
        }
        String query = target.build(true).toUriString();
        if (!query.isEmpty()) {
            view.setViewName(redirect[0] + query);
        }
    }
}
