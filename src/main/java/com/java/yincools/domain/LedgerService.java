package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.LedgerEntry;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * The only class allowed to write a LedgerEntry. Nobody ever edits money --
 * they only ever add a new fact about it -- so every write here is an
 * INSERT. A "correction" is just a row whose signedAmount is the delta
 * needed to bring the net for (jobId, type) to the newly stated total.
 */
@Service
@RequiredArgsConstructor
public class LedgerService {

    private final LedgerRepository ledgerRepo;
    private final JobRepository jobRepo;

    @Transactional
    public void adjust(EntryType type, Long jobId, Long vehicleId, Long customerId, BigDecimal newTotal, String note) {
        adjust(type, jobId, vehicleId, customerId, newTotal, note, null);
    }

    /**
     * Same as adjust(), plus which supplier the parts came from (only ever
     * meaningful for PARTS_COST). A zero-delta adjustment is normally a
     * no-op write, but if a supplier is being newly attached, it still gets
     * written -- tagging "this came from X" is itself a fact worth a row,
     * even when the amount doesn't change.
     */
    @Transactional
    public void adjust(EntryType type, Long jobId, Long vehicleId, Long customerId, BigDecimal newTotal, String note,
                        String partsSupplier) {
        write(type, jobId, vehicleId, customerId, newTotal, note, partsSupplier, LocalDate.now());
    }

    /**
     * Same as adjust(), but the entry is dated to the day the fact belongs to
     * rather than today -- e.g. parts bought yesterday, closed off this
     * morning. createdAt still records when it was actually written.
     */
    @Transactional
    public void adjustOn(LocalDate date, EntryType type, Long jobId, Long vehicleId, Long customerId,
                         BigDecimal newTotal, String note) {
        write(type, jobId, vehicleId, customerId, newTotal, note, null, date);
    }

    private void write(EntryType type, Long jobId, Long vehicleId, Long customerId, BigDecimal newTotal, String note,
                       String partsSupplier, LocalDate date) {
        BigDecimal currentNet = netFor(type, jobId);
        BigDecimal delta = newTotal.subtract(currentNet);

        if (delta.compareTo(BigDecimal.ZERO) == 0 && partsSupplier == null) {
            return;
        }

        LedgerEntry entry = new LedgerEntry();
        entry.setType(type);
        entry.setSignedAmount(delta);
        entry.setJobId(jobId);
        entry.setVehicleId(vehicleId);
        entry.setCustomerId(customerId);
        entry.setDate(date);
        entry.setNote(note);
        entry.setPartsSupplier(partsSupplier);
        entry.setCorrection(currentNet.compareTo(BigDecimal.ZERO) != 0);
        entry.setCreatedAt(Instant.now());

        ledgerRepo.save(entry);
        refreshJobCache(jobId);
    }

    /** Recording a brand new fact is mathematically identical to adjusting from a net of zero. */
    public void record(EntryType type, Long jobId, Long vehicleId, Long customerId, BigDecimal amount, String note) {
        adjust(type, jobId, vehicleId, customerId, amount, note);
    }

    public void record(EntryType type, Long jobId, Long vehicleId, Long customerId, BigDecimal amount, String note,
                        String partsSupplier) {
        adjust(type, jobId, vehicleId, customerId, amount, note, partsSupplier);
    }

    @Transactional
    public void recordShopExpense(BigDecimal amount, String note) {
        LedgerEntry entry = new LedgerEntry();
        entry.setType(EntryType.SHOP_EXPENSE);
        entry.setSignedAmount(amount);
        entry.setJobId(null);
        entry.setVehicleId(null);
        entry.setCustomerId(null);
        entry.setDate(LocalDate.now());
        entry.setNote(note);
        entry.setCorrection(false);
        entry.setCreatedAt(Instant.now());

        ledgerRepo.save(entry);
    }

    /**
     * A PARTS_COST known to belong to a customer's visit but not to any one
     * car -- e.g. a shared gas can across a fleet's jobs today. This is a
     * plain append, not a correction target: jobId is null, and a
     * jobId-keyed net (see adjust()) can't safely scope a correction to one
     * customer when jobId is null -- Spring Data renders a null parameter as
     * "IS NULL" with no customerId filter, so it would net across every
     * customer's shared costs at once. There's no described flow for editing
     * a shared cost later, so each one is just recorded once, like a shop
     * expense.
     */
    @Transactional
    public void recordSharedCost(Long customerId, BigDecimal amount, String note) {
        recordSharedCost(customerId, amount, note, null);
    }

    @Transactional
    public void recordSharedCost(Long customerId, BigDecimal amount, String note, String partsSupplier) {
        LedgerEntry entry = new LedgerEntry();
        entry.setType(EntryType.PARTS_COST);
        entry.setSignedAmount(amount);
        entry.setJobId(null);
        entry.setVehicleId(null);
        entry.setCustomerId(customerId);
        entry.setDate(LocalDate.now());
        entry.setNote(note);
        entry.setPartsSupplier(partsSupplier);
        entry.setCorrection(false);
        entry.setCreatedAt(Instant.now());

        ledgerRepo.save(entry);
    }

    /**
     * Everything bought from a supplier on one day -- states the new total,
     * writes the delta, exactly like adjust() but keyed by (supplierId, date)
     * instead of jobId.
     */
    @Transactional
    public void adjustSupplierPurchase(Long supplierId, LocalDate date, BigDecimal newTotal, String note) {
        BigDecimal currentNet = sum(ledgerRepo.findByTypeAndSupplierIdAndDate(EntryType.SUPPLIER_PURCHASE, supplierId, date));
        writeSupplierDelta(EntryType.SUPPLIER_PURCHASE, supplierId, date, newTotal, currentNet, note);
    }

    /**
     * Total paid to a supplier on a given day. Same "state the new total"
     * mental model as recordPayment on a job -- re-entering a mistyped
     * figure corrects it instead of adding a second payment.
     */
    @Transactional
    public void adjustSupplierPayment(Long supplierId, LocalDate date, BigDecimal newTotal, String note) {
        BigDecimal currentNet = supplierPaidOn(supplierId, date);
        writeSupplierDelta(EntryType.SUPPLIER_PAYMENT, supplierId, date, newTotal, currentNet, note);
    }

    public BigDecimal supplierPaidOn(Long supplierId, LocalDate date) {
        return sum(ledgerRepo.findByTypeAndSupplierIdAndDate(EntryType.SUPPLIER_PAYMENT, supplierId, date));
    }

    /** Purchases minus payments, summed straight from the ledger -- never stored. */
    public BigDecimal owedTo(Long supplierId) {
        BigDecimal owed = BigDecimal.ZERO;
        for (LedgerEntry entry : ledgerRepo.findBySupplierId(supplierId)) {
            if (entry.getType() == EntryType.SUPPLIER_PURCHASE) {
                owed = owed.add(entry.getSignedAmount());
            } else if (entry.getType() == EntryType.SUPPLIER_PAYMENT) {
                owed = owed.subtract(entry.getSignedAmount());
            }
        }
        return owed;
    }

    private void writeSupplierDelta(EntryType type, Long supplierId, LocalDate date,
                                    BigDecimal newTotal, BigDecimal currentNet, String note) {
        BigDecimal delta = newTotal.subtract(currentNet);
        if (delta.compareTo(BigDecimal.ZERO) == 0) {
            return;
        }
        LedgerEntry entry = new LedgerEntry();
        entry.setType(type);
        entry.setSignedAmount(delta);
        entry.setSupplierId(supplierId);
        entry.setDate(date);
        entry.setNote(note);
        entry.setCorrection(currentNet.compareTo(BigDecimal.ZERO) != 0);
        entry.setCreatedAt(Instant.now());
        ledgerRepo.save(entry);
    }

    private static BigDecimal sum(java.util.List<LedgerEntry> entries) {
        return entries.stream().map(LedgerEntry::getSignedAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public BigDecimal netFor(EntryType type, Long jobId) {
        return ledgerRepo.findByJobIdAndType(jobId, type).stream()
                .map(LedgerEntry::getSignedAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void refreshJobCache(Long jobId) {
        Job job = jobRepo.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException("No job with id " + jobId));

        BigDecimal charge = netFor(EntryType.CHARGE, jobId);
        BigDecimal paid = netFor(EntryType.PAYMENT, jobId);

        job.setCachedCharge(charge);
        job.setCachedPaid(paid);
        job.setCachedBalance(charge.subtract(paid));

        jobRepo.save(job);
    }
}
