package org.com.sharekhan.controller;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.strategy.instrument.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/strategies/underlying-quote") @RequiredArgsConstructor
public class ThreeCandleQuoteDiagnosticsController {
    private final ThreeCandleQuotes quotes;
    @GetMapping
    public ResponseEntity<?> quote(@RequestParam int scripCode,@RequestParam String exchange) {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null||!auth.isAuthenticated()||auth.getAuthorities().stream().noneMatch(a->"ROLE_ADMIN".equals(a.getAuthority())))
            throw new AccessDeniedException("Administrator required");
        return ResponseEntity.ok(quotes.diagnostics(scripCode,StrategyInstrumentResolver.exchange(exchange)));
    }
}
