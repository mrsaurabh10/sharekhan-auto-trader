package org.com.sharekhan.controller;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.strategy.instrument.StrategyInstrumentResolver;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** Shared instrument catalogue; listing instruments never evaluates or activates a strategy. */
@RestController @RequestMapping("/api/strategies/instruments") @RequiredArgsConstructor
public class StrategyInstrumentController {
    private final StrategyInstrumentResolver instruments;
    @GetMapping
    public ResponseEntity<?> list(@RequestParam String exchange) {
        return ResponseEntity.ok(Map.of("exchange",StrategyInstrumentResolver.exchange(exchange),"symbols",instruments.symbols(exchange)));
    }
}
