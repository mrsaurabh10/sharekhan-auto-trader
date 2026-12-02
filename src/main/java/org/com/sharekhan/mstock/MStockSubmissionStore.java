package org.com.sharekhan.mstock;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service @RequiredArgsConstructor
public class MStockSubmissionStore {
    private final JdbcTemplate jdbc;
    public record Attempt(String tag, int generation, String orderId, String outcome) {}

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<Attempt> latest(Long credential, String key) {
        return jdbc.query("SELECT tag,generation,order_id,outcome FROM mstock_order_submissions "
                + "WHERE credential_id=? AND submission_key=? ORDER BY generation DESC LIMIT 1",
            (rs, n) -> new Attempt(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4)), credential, key)
            .stream().findFirst();
    }
    @Transactional(readOnly=true, propagation=Propagation.REQUIRES_NEW)
    public boolean hasUntrackedEntry(Long credential,Long owner,Long request,String exchange,Integer scrip) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM mstock_order_submissions s JOIN trigger_trade_requests r
              ON s.submission_key LIKE 'ENTRY:REQUEST:' || r.id || ':%'
             WHERE s.credential_id=? AND r.broker_credentials_id=? AND r.app_user_id=?
               AND r.id<>coalesce(?,0) AND r.exchange=? AND r.scrip_code=? AND s.outcome IS NULL
               AND s.created_at>=? AND NOT EXISTS(SELECT 1 FROM triggered_trade_setups t
                 WHERE t.trigger_request_id=r.id AND t.status NOT IN ('REJECTED','FAILED')))
            """,Boolean.class,credential,credential,owner,request,exchange,scrip,Timestamp.from(Instant.now().minusSeconds(86400))));
    }
    public record Orphan(Long requestId,Long credentialId,String tag) {}
    @Transactional(readOnly=true)
    public java.util.List<Orphan> orphanEntries() {
        return jdbc.query("""
            SELECT r.id,s.credential_id,s.tag FROM mstock_order_submissions s JOIN trigger_trade_requests r
              ON s.submission_key='ENTRY:REQUEST:' || r.id || ':' || coalesce(r.gap_reentry_count,0)
              JOIN broker_credentials b ON b.id=s.credential_id AND b.app_user_id=r.app_user_id AND lower(b.broker_name)='mstock'
             WHERE r.broker_credentials_id=s.credential_id AND s.created_at>=? AND s.created_at<?
               AND NOT EXISTS(SELECT 1 FROM triggered_trade_setups t WHERE t.trigger_request_id=r.id)
             ORDER BY s.created_at LIMIT 25
            """,(rs,n)->new Orphan(rs.getLong(1),rs.getLong(2),rs.getString(3)),
            Timestamp.from(Instant.now().minusSeconds(86400)),Timestamp.from(Instant.now().minusSeconds(30)));
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void claim(String tag, Long credential, String key, int generation) {
        jdbc.update("INSERT INTO mstock_order_submissions (tag,credential_id,submission_key,generation,created_at) VALUES (?,?,?,?,?)",
            tag, credential, key, generation, Timestamp.from(Instant.now()));
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void accepted(String tag, String orderId) {
        if (jdbc.update("UPDATE mstock_order_submissions SET order_id=? WHERE tag=?", orderId, tag) != 1)
            throw new IllegalStateException("Missing mStock submission");
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void inactive(String tag, String outcome) {
        if (!java.util.Set.of("REFUSED", "INACTIVE_ZERO_FILL").contains(outcome)) throw new IllegalArgumentException();
        if (jdbc.update("UPDATE mstock_order_submissions SET outcome=? WHERE tag=?", outcome, tag) != 1)
            throw new IllegalStateException("Missing mStock submission");
    }
}
