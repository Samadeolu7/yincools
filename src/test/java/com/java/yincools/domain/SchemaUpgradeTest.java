package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
class SchemaUpgradeTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManagerFactory emf;
    @Autowired private TestEntityManager em;
    @Autowired private JobRepository jobRepository;
    @Autowired private LedgerRepository ledgerRepository;

    private SchemaUpgrade upgrade;
    private LedgerService ledgerService;

    @BeforeEach
    void setUp() {
        upgrade = new SchemaUpgrade(jdbc, emf);
        ledgerService = new LedgerService(ledgerRepository, jobRepository);
    }

    @Test
    void anOldDatabaseThatOnlyKnowsTheOriginalEntryTypesAcceptsTheNewOnesAfterUpgrade() {
        // What a database created before SUPPLIER_PURCHASE/SUPPLIER_PAYMENT existed looks like.
        jdbc.execute("alter table ledger_entry alter column type enum('CHARGE','PAYMENT','PARTS_COST','SHOP_EXPENSE')");
        assertThatThrownBy(() -> {
            ledgerService.adjustSupplierPurchase(1L, LocalDate.now(), new BigDecimal("5000"), "parts bought");
            em.flush();
        }).as("the bug being guarded against").isNotNull();
        em.clear();

        upgrade.widenLedgerTypeColumn();
        upgrade.widenLedgerTypeColumn(); // a second boot finds nothing to do

        ledgerService.adjustSupplierPurchase(1L, LocalDate.now(), new BigDecimal("5000"), "parts bought");
        ledgerService.adjustSupplierPayment(1L, LocalDate.now(), new BigDecimal("2000"), "paid");
        em.flush();
        assertThat(ledgerRepository.findBySupplierId(1L)).extracting(e -> e.getType())
                .containsExactlyInAnyOrder(EntryType.SUPPLIER_PURCHASE, EntryType.SUPPLIER_PAYMENT);
    }

    @Test
    void existingJobsAreMarkedStartedOnceButJobsAcceptedLaterStayOpen() {
        Job before = job(LocalDate.of(2026, 11, 3));

        upgrade.afterPropertiesSet();
        em.clear();
        assertThat(jobRepository.findById(before.getId()).orElseThrow().getStartedOn())
                .isEqualTo(LocalDate.of(2026, 11, 3));

        Job acceptedAfterUpgrade = job(LocalDate.of(2026, 12, 1));
        upgrade.afterPropertiesSet(); // the next boot
        em.clear();
        assertThat(jobRepository.findById(acceptedAfterUpgrade.getId()).orElseThrow().getStartedOn())
                .as("an open job must not be marked started by a later boot").isNull();
    }

    private Job job(LocalDate date) {
        Job job = new Job();
        job.setDate(date);
        job.setStartedOn(null);
        return em.persistAndFlush(job);
    }
}
