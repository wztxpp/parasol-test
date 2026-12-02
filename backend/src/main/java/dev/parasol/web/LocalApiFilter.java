package dev.parasol.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 本地工作台请求边界；阻止外部网页和调用链访问编辑或运行入口。
 * 不提供团队认证，不用于把工作台开放到局域网或公网。
 */
@Component
public class LocalApiFilter extends OncePerRequestFilter {

    private static final Set<String> LOCAL_NAMES = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    /**
     * 在 Spring 路由前检查本地 API 的 Host、工作台写入标识和执行器标识。
     * @param request Servlet 收到的 HTTP 请求
     * @param response 拒绝时写入状态和简短 JSON 说明
     * @param filterChain 通过检查时继续路由
     * @throws IOException Servlet 响应写入失败
     * @throws ServletException 后续 Servlet 过滤器或路由失败
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws IOException, ServletException {
        // 判断规范化路径；非 API 页面交给静态资源处理。
        String path = request.getServletPath();
        if (!path.equals("/api") && !path.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }

        // 非本机 Host（例如被解析到本机的任意域名）不能访问 API。
        boolean localHost = LOCAL_NAMES.contains(request.getServerName().toLowerCase(Locale.ROOT));
        if (!localHost) {
            deny(response);
            return;
        }

        // 示例业务接口允许执行器调用，不允许同一调用链递归访问管理接口。
        boolean demoFixture = path.equals("/api/demo/session") || path.startsWith("/api/demo/profile/");
        if (!demoFixture && request.getHeader("X-Parasol-Runner") != null) {
            deny(response);
            return;
        }

        // 跨站简单请求不能携带自定义头；工作台不启用 CORS。
        boolean mutating = !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod());
        boolean workbench = "workbench".equals(request.getHeader("X-Parasol-Client"));
        if (!demoFixture && mutating && !workbench) {
            deny(response);
            return;
        }

        // 工作台包含环境设置，禁止浏览器与中间服务缓存 API 响应。
        response.setHeader("Cache-Control", "no-store");
        filterChain.doFilter(request, response);
    }

    /**
     * 拒绝不符合本地 API 边界的请求，不输出其来源或配置。
     * @param response 尚未提交的 HTTP 响应
     * @throws IOException JSON 响应无法写入时由 Servlet 处理
     */
    private void deny(HttpServletResponse response) throws IOException {
        // 保持与其他 HTTP 错误相同的 message 字段。
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"此请求不允许访问本地工作台\"}");
    }
}
