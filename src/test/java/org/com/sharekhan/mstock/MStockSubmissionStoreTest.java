package org.com.sharekhan.mstock;

import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest(properties="spring.jpa.hibernate.ddl-auto=create-drop")
@Import(MStockSubmissionStore.class)
@Transactional(propagation=Propagation.NOT_SUPPORTED)
class MStockSubmissionStoreTest {
    @Autowired MStockSubmissionStore store;
    @Autowired PlatformTransactionManager transactions;
    @Autowired org.com.sharekhan.repository.TriggerTradeRequestRepository requests;
    @Autowired org.com.sharekhan.repository.BrokerCredentialsRepository accounts;
    @Autowired org.com.sharekhan.repository.TriggeredTradeSetupRepository trades;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Test void untrackedSubmissionBlocksOtherRequestsAndOrphanScanIsOwnershipScoped() {
        var account=accounts.saveAndFlush(org.com.sharekhan.entity.BrokerCredentialsEntity.builder().brokerName("MStock").appUserId(42L).active(true).build());
        var request=requests.saveAndFlush(org.com.sharekhan.entity.TriggerTradeRequestEntity.builder().appUserId(42L).brokerCredentialsId(account.getId())
                .source("strategy:THREE_CANDLE_ATM").scripCode(64038).exchange("NF").status(org.com.sharekhan.enums.TriggeredTradeStatus.REJECTED).build());
        store.claim("MSorphan",account.getId(),"ENTRY:REQUEST:"+request.getId()+":0",1);
        jdbc.update("UPDATE mstock_order_submissions SET created_at=? WHERE tag='MSorphan'",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)));
        assertThat(store.hasUntrackedEntry(account.getId(),42L,99999L,"NF",64038)).isTrue();
        assertThat(store.hasUntrackedEntry(account.getId(),42L,request.getId(),"NF",64038)).isFalse();
        assertThat(store.hasUntrackedEntry(account.getId(),43L,99999L,"NF",64038)).isFalse();
        assertThat(store.orphanEntries()).anyMatch(r->r.requestId().equals(request.getId())&&r.credentialId().equals(account.getId()));
        trades.saveAndFlush(org.com.sharekhan.entity.TriggeredTradeSetupEntity.builder().triggerRequestId(request.getId()).status(org.com.sharekhan.enums.TriggeredTradeStatus.EXITED_SUCCESS).build());
        assertThat(store.hasUntrackedEntry(account.getId(),42L,99999L,"NF",64038)).isFalse();
        assertThat(store.orphanEntries()).noneMatch(r->r.requestId().equals(request.getId()));
    }
    @Test void claimSurvivesRollbackAndRecordsRefusal() {
        new TransactionTemplate(transactions).execute(status->{ store.claim("MSrollback",7L,"EXIT:88",1);status.setRollbackOnly();return null; });
        assertThat(store.latest(7L,"EXIT:88")).isPresent();
        assertThatThrownBy(()->store.claim("MSdifferent",7L,"EXIT:88",1)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        store.accepted("MSrollback","12345");store.inactive("MSrollback","REFUSED");
        assertThat(store.latest(7L,"EXIT:88").orElseThrow().orderId()).isEqualTo("12345");
        assertThat(store.latest(7L,"EXIT:88").orElseThrow().outcome()).isEqualTo("REFUSED");
    }
    @Test void competingWorkersOnlyPermitOneSender() throws Exception {
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> work=()->{start.await();try{store.claim("MSconcurrent",8L,"ENTRY:99",1);return true;}
                catch(org.springframework.dao.DataIntegrityViolationException duplicate){return false;}};
            var a=pool.submit(work);var b=pool.submit(work);start.countDown();
            assertThat(java.util.List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
        } finally {pool.shutdownNow();}
    }
}
