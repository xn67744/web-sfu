package com.mti.webrtc.sfu.api;

import com.mti.webrtc.sfu.config.SfuProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class ApiKeyFilter extends OncePerRequestFilter {

	private final SfuProperties.Auth cfg;

	public ApiKeyFilter(SfuProperties props) {
		this.cfg = props.getAuth();
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return cfg.getApiKey().isBlank() || !request.getRequestURI().startsWith("/api/")
				|| "OPTIONS".equals(request.getMethod());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String key = request.getHeader("X-Api-Key");
		if (key == null) {
			key = request.getParameter("apiKey");
		}
		if (key == null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
				cfg.getApiKey().getBytes(StandardCharsets.UTF_8))) {
			response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
			response.setContentType("application/json");
			response.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"X-Api-Key required\"}");
			return;
		}
		chain.doFilter(request, response);
	}
}
