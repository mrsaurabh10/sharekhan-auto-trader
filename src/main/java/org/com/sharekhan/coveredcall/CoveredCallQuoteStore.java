package org.com.sharekhan.coveredcall;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CoveredCallQuoteStore {
  private final CoveredCallLastQuoteRepository quotes;

  private static String identity(ScriptMasterEntity s) {
    return String.join(
        "|",
        Objects.toString(s.getScripCode()),
        Objects.toString(s.getExchange()),
        Objects.toString(s.getTradingSymbol()),
        Objects.toString(s.getInstrumentType()),
        Objects.toString(s.getExpiry()),
        Objects.toString(s.getOptionType()),
        Objects.toString(s.getStrikePrice()),
        Objects.toString(s.getLotSize()));
  }

  private static String id(String identity) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(identity.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Transactional(readOnly = true)
  public Optional<CoveredCallLastQuote> read(ScriptMasterEntity script) {
    String identity = identity(script);
    return quotes.findById(id(identity)).filter(q -> identity.equals(q.getIdentity()));
  }

  @Transactional
  public void remember(ScriptMasterEntity script, double ltp, Instant at) {
    if (!Double.isFinite(ltp)
        || ltp <= 0
        || at == null
        || !at.isAfter(Instant.EPOCH)
        || at.isAfter(Instant.now())) return;
    at = at.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    String identity = identity(script), id = id(identity);
    var row =
        quotes
            .findById(id)
            .orElseGet(
                () -> {
                  var q = new CoveredCallLastQuote();
                  q.setId(id);
                  q.setIdentity(identity);
                  return q;
                });
    if (!identity.equals(row.getIdentity()))
      throw new IllegalStateException("Quote identity changed");
    if (row.getLtpAt() != null && !row.getLtpAt().isBefore(at)) return;
    row.setLtp(ltp);
    row.setLtpAt(at);
    quotes.saveAndFlush(row);
  }
}
