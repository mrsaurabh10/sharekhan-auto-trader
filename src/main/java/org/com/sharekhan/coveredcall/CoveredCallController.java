package org.com.sharekhan.coveredcall;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

@Controller
@RequiredArgsConstructor
public class CoveredCallController {
  private final CoveredCallService service;
  private final CoveredCallQuotes quotes;
  private final CoveredCallCloseService closeService;

  @GetMapping("/covered-call")
  public String page() {
    return "covered-call";
  }

  @GetMapping("/api/covered-calls/accounts")
  @ResponseBody
  public Object accounts() {
    return service.accounts();
  }

  @GetMapping("/api/covered-calls/stocks")
  @ResponseBody
  public Object stocks() {
    return service.stocks();
  }

  @GetMapping("/api/covered-calls/calls")
  @ResponseBody
  public Object calls(@RequestParam Integer stockCode) {
    return service.calls(stockCode);
  }

  @GetMapping("/api/covered-calls/quotes")
  @ResponseBody
  public Object quotes(
      @RequestParam int stockCode,
      @RequestParam(required = false) Integer callCode,
      @RequestParam(defaultValue = "1") int lots) {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(quotes.read(stockCode, callCode, lots));
  }

  @GetMapping("/api/covered-calls/holdings")
  @ResponseBody
  public Object holdings(@RequestParam Long brokerId) {
    return service.inventory(brokerId);
  }

  @GetMapping("/api/covered-calls/positions")
  @ResponseBody
  public Object positions(@RequestParam Long brokerId) {
    return service.positionViews(brokerId);
  }

  @GetMapping("/api/covered-calls/broker-report")
  @ResponseBody
  public Object brokerReport(@RequestParam Long brokerId, @RequestParam Integer stockCode) {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(service.brokerReport(brokerId, stockCode));
  }

  @PostMapping("/api/covered-calls/preview")
  @ResponseBody
  public Object preview(@RequestBody CoveredCallService.Order order) {
    return service.preview(order);
  }

  @PostMapping("/api/covered-calls/sell")
  @ResponseBody
  public Object sell(@RequestBody CoveredCallService.Order order) {
    return service.submit(order, false);
  }

  @PostMapping("/api/covered-calls/buy-stock")
  @ResponseBody
  public Object buy(@RequestBody CoveredCallService.Order order) {
    return service.submit(order, true);
  }

  @GetMapping("/api/covered-calls/{id}/close-review")
  @ResponseBody
  public Object closeReview(@PathVariable String id) {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(closeService.review(id, null));
  }

  @PostMapping("/api/covered-calls/{id}/close-preview")
  @ResponseBody
  public Object closePreview(
      @PathVariable String id, @RequestBody CoveredCallCloseService.Limits limits) {
    return closeService.review(id, limits);
  }

  @PostMapping("/api/covered-calls/{id}/close-both")
  @ResponseBody
  public Object closeBoth(
      @PathVariable String id, @RequestBody CoveredCallCloseService.Limits limits) {
    return closeService.confirm(id, limits);
  }

  @PostMapping("/api/covered-calls/{id}/pause-stock-exit")
  @ResponseBody
  public Object pauseClose(@PathVariable String id) {
    return closeService.pause(id);
  }

  @GetMapping("/api/covered-calls/close-jobs")
  @ResponseBody
  public Object closeJobs(@RequestParam Long brokerId) {
    return org.springframework.http.ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(closeService.list(brokerId));
  }

  @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
  @ResponseBody
  public org.springframework.http.ResponseEntity<?> status(
      org.springframework.web.server.ResponseStatusException ex) {
    return org.springframework.http.ResponseEntity.status(ex.getStatusCode())
        .body(
            java.util.Map.of(
                "message",
                ex.getReason() == null ? "Request could not be completed" : ex.getReason()));
  }

  @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
  @ResponseBody
  public org.springframework.http.ResponseEntity<?> denied() {
    return org.springframework.http.ResponseEntity.status(403)
        .body(java.util.Map.of("message", "Choose your own account"));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  @ResponseBody
  public org.springframework.http.ResponseEntity<?> invalid(IllegalArgumentException ex) {
    return org.springframework.http.ResponseEntity.badRequest()
        .body(java.util.Map.of("message", "Check the quantity and prices"));
  }
}
