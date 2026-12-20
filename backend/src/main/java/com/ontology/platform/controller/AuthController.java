package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 认证相关接口控制器。
 *
 * <p>职责：提供用户登录与获取当前登录用户信息的 REST 接口。</p>
 *
 * <p>主要依赖：{@link AuthService}（处理登录校验、令牌签发与当前用户信息查询）。</p>
 *
 * <p>接口路径前缀：{@code /api/auth}。</p>
 *
 * <p>鉴权说明：{@code /api/auth/login} 在 {@code AuthFilter} 中属于免鉴权放行路径；
 * {@code /api/auth/me} 需要携带有效的 Bearer 访问令牌。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 认证业务服务。 */
    private final AuthService authService;

    /**
     * 构造器注入认证服务。
     *
     * @param authService 认证业务服务
     */
    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /**
     * 用户登录接口。
     *
     * <p>接口：{@code POST /api/auth/login}，免鉴权。请求体通常包含用户名与密码，
     * 由 {@link AuthService#login} 校验成功后返回令牌及用户信息。</p>
     *
     * @param body 登录请求体（JSON 反序列化为 Map）
     * @return 包含令牌与用户信息的统一成功响应
     */
    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(authService.login(body));
    }

    /**
     * 获取当前登录用户信息接口。
     *
     * <p>接口：{@code GET /api/auth/me}，需要登录令牌；用户上下文由 {@code AuthFilter} 写入请求属性。</p>
     *
     * @return 当前用户信息的统一成功响应
     */
    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me() {
        return ApiResponse.ok(authService.me());
    }
}
