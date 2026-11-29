package com.documind.foundation.exceptions;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotRoleException;
import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.foundation.errorcode.BaseErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.tomcat.util.http.fileupload.impl.FileSizeLimitExceededException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Optional;

/**
 * 全局异常处理器
 *
 * <p>通过 {@link RestControllerAdvice @RestControllerAdvice} 把本类注册为「所有 Controller 的全局增强」，
 * 由 {@link ExceptionHandler @ExceptionHandler} 按异常类型分发给下方各个处理方法，
 * 统一转换为 {@link Result} 响应结构返回，避免异常堆栈直接暴露给前端。
 *
 * <p>关键注解说明：
 * <ul>
 *   <li>{@link RestControllerAdvice}：组合了 {@code @ControllerAdvice + @ResponseBody}，
 *       声明本类是全局异常/增强处理器，作用于所有 Controller。</li>
 *   <li>{@link ExceptionHandler @ExceptionHandler(X.class)}：标注方法处理某类异常；
 *       异常类型匹配遵循「最近父类优先」，精确类型的方法优先于父类型。</li>
 *   <li>{@link Value @Value}：注入 Spring 配置文件中的属性值。</li>
 *   <li>{@link SneakyThrows @SneakyThrows}（Lombok）：让方法可以抛出受检异常而无需显式声明或捕获。</li>
 *   <li>{@link Slf4j @Slf4j}（Lombok）：自动生成 {@code log} 日志对象。</li>
 * </ul>
 *
 * <p>注意：本处理器只拦截进入 DispatcherServlet 的 MVC 异常；
 * Spring Security 过滤器链上抛出的认证/授权异常不会被这里捕获，需在 Security 配置中单独处理。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 单文件上传大小上限，取自配置 {@code spring.servlet.multipart.max-file-size}
     */
    @Value("${spring.servlet.multipart.max-file-size}")
    private String maxFileSize;

    /**
     * 单次请求大小上限，取自配置 {@code spring.servlet.multipart.max-request-size}
     */
    @Value("${spring.servlet.multipart.max-request-size}")
    private String maxRequestSize;

    /**
     * 处理参数校验异常
     *
     * <p>Controller 方法参数标注 {@code @Valid} / {@code @Validated} 校验失败时抛出
     * {@link MethodArgumentNotValidException}。这里取出第一个字段错误信息返回给前端。
     *
     * @param request 当前请求（用于日志记录方法、URL）
     * @param ex      参数校验异常
     * @return 统一失败响应
     */
    @SneakyThrows
    @ExceptionHandler(value = MethodArgumentNotValidException.class)
    public Result<Void> validExceptionHandler(HttpServletRequest request, MethodArgumentNotValidException ex) {
        // BindingResult 中保存了所有字段级校验错误
        BindingResult bindingResult = ex.getBindingResult();
        // 借助 Hutool 的 CollectionUtil 取第一个字段错误（首个不合法字段）
        FieldError firstFieldError = CollectionUtil.getFirst(bindingResult.getFieldErrors());
        // 用 Optional 防御性取出错误信息，字段错误不存在时回退为空串
        String exceptionStr = Optional.ofNullable(firstFieldError)
                .map(FieldError::getDefaultMessage)
                .orElse(StrUtil.EMPTY);
        log.error("[{}] {} [ex] {}", request.getMethod(), getUrl(request), exceptionStr);
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), exceptionStr);
    }

    /**
     * 处理业务异常（{@link AbstractException} 及其子类）
     *
     * <p>根据是否有原始异常（cause）选择不同的日志方式：
     * 有 cause 时直接打印完整堆栈；无 cause 时手动截取前 5 行堆栈便于定位。
     *
     * @param request   当前请求
     * @param exception 业务异常
     * @return 统一失败响应
     */
    @ExceptionHandler(value = AbstractException.class)
    public Result<Void> abstractException(HttpServletRequest request, AbstractException exception) {
        if (exception.getCause() != null) {
            // 存在原始异常，直接打印完整堆栈（含 cause）
            log.error("[{}] {} [ex] {}", request.getMethod(), request.getRequestURL().toString(),
                    exception, exception.getCause());
        } else {
            // 无原始异常，手动拼接异常类名 + 前 5 行堆栈，避免全量堆栈刷屏
            StringBuilder stackTraceBuilder = new StringBuilder();
            stackTraceBuilder.append(exception.getClass().getName())
                    .append(": ").append(exception.getErrorMessage()).append("\n");
            StackTraceElement[] stackTrace = exception.getStackTrace();
            for (int i = 0; i < Math.min(5, stackTrace.length); i++) {
                stackTraceBuilder.append("\tat ").append(stackTrace[i]).append("\n");
            }
            log.error("[{}] {} [ex] {} \n\n{}", request.getMethod(),
                    request.getRequestURL().toString(), exception, stackTraceBuilder);
        }
        return Results.failure(exception);
    }

    /**
     * 拦截未登录异常
     *
     * <p>由 sa-token 认证框架抛出（需引入 sa-token 依赖后生效），
     * 统一返回「未登录或登录已过期」的客户端错误。
     */
    @ExceptionHandler(value = NotLoginException.class)
    public ResponseEntity<Result<Void>> notLoginException(HttpServletRequest request, NotLoginException ex) {
        log.warn("[{}] {} [auth] not-login", request.getMethod(), request.getRequestURI());
        return unauthenticated();
    }

    @ExceptionHandler(UnauthenticatedException.class)
    public ResponseEntity<Result<Void>> unauthenticated() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Results.failure(BaseErrorCode.UNAUTHENTICATED.code(), BaseErrorCode.UNAUTHENTICATED.message()));
    }

    /**
     * 拦截无角色权限异常
     *
     * <p>由 sa-token 认证框架抛出（需引入 sa-token 依赖后生效），
     * 统一返回「权限不足」的客户端错误。
     */
    @ExceptionHandler(value = NotRoleException.class)
    public ResponseEntity<Result<Void>> notRoleException(HttpServletRequest request, NotRoleException ex) {
        log.warn("[{}] {} [auth] no-role", request.getMethod(), request.getRequestURI());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Results.failure(BaseErrorCode.FORBIDDEN.code(), BaseErrorCode.FORBIDDEN.message()));
    }

    /**
     * 拦截文件上传大小超限异常
     *
     * <p>区分「单个文件超限」和「整个请求超限」两种情形，
     * 并把配置的大小上限拼进提示文案，方便前端展示。
     */
    @ExceptionHandler(value = MaxUploadSizeExceededException.class)
    public Result<Void> maxUploadSizeExceededException(HttpServletRequest request, MaxUploadSizeExceededException ex) {
        log.warn("[{}] {} [upload] 文件上传大小超限: {}", request.getMethod(), getUrl(request), ex.getMessage());
        String message;
        // 依据 cause 链判断是单个文件超限（FileSizeLimitExceededException）还是请求总大小超限
        if (ex.getCause() instanceof IllegalStateException
                && ex.getCause().getCause() instanceof FileSizeLimitExceededException) {
            message = "上传文件大小超过限制，单个文件最大允许 " + maxFileSize;
        } else {
            message = "上传请求大小超过限制，单次请求最大允许 " + maxRequestSize;
        }
        return Results.failure(BaseErrorCode.CLIENT_ERROR.code(), message);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> resourceNotFound(HttpServletRequest request) {
        log.warn("[{}] {} [not-found]", request.getMethod(), request.getRequestURI());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Results.failure("404", "接口不存在或尚未实现"));
    }

    /**
     * 兜底拦截所有未捕获异常
     *
     * <p>作为最后一道防线：任何未被上面精确 {@link ExceptionHandler} 匹配的异常都会走到这里，
     * 只记录日志、返回通用系统错误，绝不把异常堆栈泄漏给前端。
     */
    @ExceptionHandler(value = Throwable.class)
    public Result<Void> defaultErrorHandler(HttpServletRequest request, Throwable throwable) {
        log.error("[{}] {} ", request.getMethod(), getUrl(request), throwable);
        return Results.failure();
    }

    /**
     * 拼接请求 URL（含查询参数），用于日志记录
     *
     * @param request 当前请求
     * @return 完整 URL，如 {@code /api/documind/user/me?page=1}
     */
    private String getUrl(HttpServletRequest request) {
        if (StrUtil.isBlank(request.getQueryString())) {
            return request.getRequestURL().toString();
        }
        return request.getRequestURL().toString() + "?" + request.getQueryString();
    }

}
