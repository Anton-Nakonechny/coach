package com.coach.web;

import com.auth.client.AuthenticatedUser;
import com.coach.noam.NoamCaller;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Resolves a {@link NoamCaller} controller parameter: {@link NoamCaller.Token} when the
 * request carries a valid Bearer token (the auth filter authenticated it), else
 * {@link NoamCaller.Legacy}.
 */
public class NoamCallerResolver implements HandlerMethodArgumentResolver {

    private static final String BEARER_PREFIX = "Bearer ";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == NoamCaller.class;
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        var request = webRequest.getNativeRequest(HttpServletRequest.class);
        var header = request.getHeader("Authorization");
        if (AuthenticatedUser.from(request).isPresent() && header != null && header.startsWith(BEARER_PREFIX))
            return new NoamCaller.Token(header.substring(BEARER_PREFIX.length()).trim());
        return new NoamCaller.Legacy();
    }
}
