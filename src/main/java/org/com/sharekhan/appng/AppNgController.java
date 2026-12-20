package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/trades/app-ng")
@RequiredArgsConstructor
public class AppNgController {
    private final AppNgMarket market;
    private final AppNgTrading trading;

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> appError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }

    @GetMapping("/instruments")
    List<AppNgMarket.Instrument> instruments() {
        return market.instruments();
    }

    @GetMapping("/screen/{futureId}")
    AppNgTrading.Snapshot screen(@PathVariable int futureId) {
        return trading.snapshot(futureId);
    }

    @GetMapping("/chart/{futureId}")
    List<AppNgMarket.Candle> chart(@PathVariable int futureId, @RequestParam(defaultValue = "5") int minutes) {
        market.future(market.chain(), futureId);
        return market.chart(futureId, minutes);
    }
}
