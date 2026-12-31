package run.halo.goodnight;

import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;

/**
 * 晚安计划 MCP 工具的调用者权限校验：按 Halo 角色判定，与后台接口同口径。
 *
 * <p>读工具要求 {@code role-template-goodnight-view}，写/发信工具要求
 * {@code role-template-goodnight-manage}（其依赖包含 view）。Halo 内置超级管理员由
 * {@link RoleService#contains} 直接放行。</p>
 */
final class GoodnightMcpAuth {

    static final String VIEW_ROLE = "role-template-goodnight-view";
    static final String MANAGE_ROLE = "role-template-goodnight-manage";

    private final RoleService roleService;

    GoodnightMcpAuth(RoleService roleService) {
        this.roleService = roleService;
    }

    Mono<Boolean> canView() {
        return hasRole(VIEW_ROLE);
    }

    Mono<Boolean> canManage() {
        return hasRole(MANAGE_ROLE);
    }

    private Mono<Boolean> hasRole(String role) {
        if (roleService == null) {
            return Mono.just(false);
        }
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(Authentication::getName)
            .filter(name -> !name.isBlank())
            .flatMap(username -> roleService.getRolesByUsername(username).collect(Collectors.toSet()))
            .flatMap(roleNames -> roleService.contains(roleNames, Set.of(role)))
            .defaultIfEmpty(false)
            .onErrorReturn(false);
    }
}
