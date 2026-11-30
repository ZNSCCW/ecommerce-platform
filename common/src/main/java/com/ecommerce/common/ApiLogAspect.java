package com.ecommerce.common;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 接口日志切面 - 记录请求参数、耗时。
 *
 * <p>参数里可能包含密码 / token，落日志前统一脱敏：登录接口的
 * {@code LoginRequest.toString()} 会带明文密码，原实现直接打出来属于凭据泄露。
 */
@Slf4j
@Aspect
@Component
public class ApiLogAspect {

    /** 匹配 password=xxx、"password":"xxx"、token: xxx 等形态，保留字段名只打码值 */
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|credential)(\\s*[=:]\\s*)(\"?)([^,}\\s\"]*)");

    private static final int MAX_ARG_LENGTH = 500;

    @Around("execution(* com.ecommerce..controller..*.*(..))")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        HttpServletRequest request = attrs != null ? attrs.getRequest() : null;

        String method = request != null ? request.getMethod() : "";
        String uri = request != null ? request.getRequestURI() : "";
        String className = joinPoint.getSignature().getDeclaringTypeName();
        String methodName = joinPoint.getSignature().getName();
        String args = safeArgs(joinPoint.getArgs());

        long start = System.currentTimeMillis();
        try {
            Object result = joinPoint.proceed();
            log.info("[API] {} {} → {}.{}({}) | 耗时: {}ms", method, uri, className, methodName,
                    args, System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            log.error("[API] {} {} → {}.{} | 耗时: {}ms | 异常: {}", method, uri, className, methodName,
                    System.currentTimeMillis() - start, e.getMessage());
            throw e;
        }
    }

    private String safeArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return "";
        }
        String joined = Arrays.stream(args)
                .map(arg -> arg == null ? "null" : String.valueOf(arg))
                .collect(Collectors.joining(", "));
        String masked = SENSITIVE.matcher(joined).replaceAll("$1$2$3***");
        return masked.length() > MAX_ARG_LENGTH ? masked.substring(0, MAX_ARG_LENGTH) + "..." : masked;
    }
}
