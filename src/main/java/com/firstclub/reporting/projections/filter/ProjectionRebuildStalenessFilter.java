package com.firstclub.reporting.projections.filter;

import com.firstclub.reporting.projections.service.ProjectionRebuildCoordinator;
import com.firstclub.reporting.projections.service.ProjectionRebuildService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Servlet filter that adds a {@code X-Projection-Rebuilding} response header
 * when one or more projections are currently in BUILDING state.
 *
 * <p>The header value is a comma-separated list of projection names, e.g.:
 * <pre>
 *   X-Projection-Rebuilding: customer_billing_summary,merchant_revenue
 * </pre>
 *
 * <p>Consumers of projection-backed API endpoints can inspect this header to
 * decide whether to fall back to source entity queries or to show a stale-data
 * indicator in their UI.
 *
 * <p>Only applied to requests under {@code /api/v2/admin/projections} to avoid
 * overhead on non-projection paths.
 */
@Component
@RequiredArgsConstructor
public class ProjectionRebuildStalenessFilter extends OncePerRequestFilter {

    static final String HEADER_NAME = "X-Projection-Rebuilding";

    private final ProjectionRebuildCoordinator rebuildCoordinator;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {

        Set<String> rebuilding = ProjectionRebuildService.SUPPORTED_PROJECTIONS.stream()
                .filter(rebuildCoordinator::isRebuilding)
                .collect(Collectors.toSet());

        if (!rebuilding.isEmpty()) {
            response.setHeader(HEADER_NAME, String.join(",", rebuilding));
        }

        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/v2/admin/projections");
    }
}
