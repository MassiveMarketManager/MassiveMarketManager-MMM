package com.massivemarketmanager.backend.security;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.security.SecurityLog.Event;
import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import com.massivemarketmanager.backend.user.CurrentUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
@RequiredArgsConstructor
public class JwtTokenFilter extends OncePerRequestFilter {

    private final AccessTokens accessTokens;
    private final TokenService tokenService;
    private final SecurityLog securityLog;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {

        // Validated and read in one step: a token that expires in between cannot cause an error.
        // Only live sessions of active accounts: after a sign-out, or when the account is blocked or
        // deleted, a token must stop working at once, not when it expires.
        AccessTokens.Checked token = accessTokens.check(request);
        CurrentUser user = token instanceof AccessTokens.Subject subject
                ? tokenService.findSignedIn(subject).orElse(null)
                : null;

        if (user == null) {
            // Only here: RequestLimitFilter has read the same token before, and each request counts once.
            switch (token) {
                case AccessTokens.Refused.NONE_SENT -> { /* nothing was rejected */ }
                case AccessTokens.Refused.EXPIRED ->
                        securityLog.count(Event.ACCESS_TOKEN_REJECTED, Reason.EXPIRED, request);
                case AccessTokens.Refused.INVALID ->
                        securityLog.count(Event.ACCESS_TOKEN_REJECTED, Reason.INVALID, request);
                case AccessTokens.Subject over -> // the signature was valid, so both ids are ours
                        securityLog.count(Event.ACCESS_TOKEN_REJECTED, Reason.SESSION_OVER, over.userId(),
                                over.sessionId(), request);
            }
            filterChain.doFilter(request, response);
            return;
        }

        var authority = new SimpleGrantedAuthority("ROLE_" + user.role().name());
        var auth = new UsernamePasswordAuthenticationToken(user, null, List.of(authority));
        auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

        SecurityContextHolder.getContext().setAuthentication(auth);
        filterChain.doFilter(request, response);
    }
}
