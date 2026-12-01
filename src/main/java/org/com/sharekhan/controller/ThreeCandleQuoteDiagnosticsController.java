package org.com.sharekhan.controller;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.strategy.instrument.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/strategies") @RequiredArgsConstructor
public class ThreeCandleQuoteDiagnosticsController {
    private final ThreeCandleQuotes quotes;
    private final ThreeCandleOptionFeeds optionFeeds;
    private final org.com.sharekhan.repository.ScriptMasterRepository scripts;
    @GetMapping("/underlying-quote")
    public ResponseEntity<?> quote(@RequestParam int scripCode,@RequestParam String exchange) {
        admin();
        return ResponseEntity.ok(quotes.diagnostics(scripCode,StrategyInstrumentResolver.exchange(exchange)));
    }
    @GetMapping("/option-book")
    public ResponseEntity<?> optionBook(@RequestParam int scripCode,@RequestParam(defaultValue="1") int lots,
            @RequestParam(defaultValue="false") boolean watch) {
        admin();
        var option=scripts.findByScripCode(scripCode);
        var result=quotes.optionBook(option,lots); // Validate metadata and lots before retaining any route.
        if(watch) {
            optionFeeds.warm("THREE_CANDLE_DIAGNOSTIC:"+scripCode,option,java.time.Instant.now().plusSeconds(30));
            result=quotes.optionBook(option,lots);
        }
        return ResponseEntity.ok(result);
    }
    private static void admin() {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null||!auth.isAuthenticated()||auth.getAuthorities().stream().noneMatch(a->"ROLE_ADMIN".equals(a.getAuthority())))
            throw new AccessDeniedException("Administrator required");
    }
}
