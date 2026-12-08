package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.LedgerEntry;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.SupplierRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Who Dad buys parts from, and what he owes each of them. The owed amount
 * is never stored -- always LedgerService.owedTo(), a sum over
 * SUPPLIER_PURCHASE / SUPPLIER_PAYMENT rows.
 */
@Service
public class SupplierService {

    private final SupplierRepository supplierRepo;
    private final LedgerRepository ledgerRepo;
    private final LedgerService ledgerService;
    private final String creditSupplierName;

    public SupplierService(SupplierRepository supplierRepo, LedgerRepository ledgerRepo, LedgerService ledgerService,
                           @Value("${app.credit-supplier.name:}") String creditSupplierName) {
        this.supplierRepo = supplierRepo;
        this.ledgerRepo = ledgerRepo;
        this.ledgerService = ledgerService;
        this.creditSupplierName = creditSupplierName;
    }

    /** Typed name → Supplier, creating it on first use. Blank → null (no supplier). Case-insensitive match. */
    @Transactional
    public Supplier findOrCreate(String name) {
        if (!StringUtils.hasText(name)) {
            return null;
        }
        String cleaned = name.trim().replaceAll("\\s+", " ");
        return supplierRepo.findFirstByNameIgnoreCase(cleaned).orElseGet(() -> {
            Supplier supplier = new Supplier();
            supplier.setName(cleaned);
            return supplierRepo.save(supplier);
        });
    }

    public Supplier get(Long id) {
        return supplierRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("No supplier with id " + id));
    }

    public Optional<Supplier> findById(Long id) {
        return id == null ? Optional.empty() : supplierRepo.findById(id);
    }

    /** Names for the supplier chips/autocomplete: every supplier so far, plus the configured credit supplier. */
    public List<String> nameSuggestions() {
        Set<String> names = new LinkedHashSet<>();
        if (StringUtils.hasText(creditSupplierName)) {
            names.add(creditSupplierName.trim());
        }
        supplierRepo.findAllByOrderByNameAsc().forEach(s -> names.add(s.getName()));
        return new ArrayList<>(names);
    }

    public BigDecimal owedTo(Long supplierId) {
        return ledgerService.owedTo(supplierId);
    }

    public record SupplierBalance(Supplier supplier, BigDecimal owed) {
    }

    /** Every supplier with what we owe them, biggest debt first. */
    public List<SupplierBalance> balances() {
        return supplierRepo.findAllByOrderByNameAsc().stream()
                .map(s -> new SupplierBalance(s, owedTo(s.getId())))
                .sorted(Comparator.comparing(SupplierBalance::owed).reversed())
                .toList();
    }

    public BigDecimal totalOwed() {
        BigDecimal total = BigDecimal.ZERO;
        for (LedgerEntry entry : ledgerRepo.findBySupplierIdIsNotNull()) {
            if (entry.getType() == EntryType.SUPPLIER_PURCHASE) {
                total = total.add(entry.getSignedAmount());
            } else if (entry.getType() == EntryType.SUPPLIER_PAYMENT) {
                total = total.subtract(entry.getSignedAmount());
            }
        }
        return total;
    }

    /** "Total paid to this supplier on this day" -- re-entering corrects it, never double-counts. */
    @Transactional
    public void recordPaymentTotal(Long supplierId, LocalDate date, BigDecimal totalPaidThatDay) {
        get(supplierId);
        if (totalPaidThatDay.signum() < 0) {
            throw new IllegalArgumentException("Payment can't be negative");
        }
        ledgerService.adjustSupplierPayment(supplierId, date, totalPaidThatDay, null);
    }

    public BigDecimal paidOn(Long supplierId, LocalDate date) {
        return ledgerService.supplierPaidOn(supplierId, date);
    }

    @Transactional
    public void updateDetails(Long supplierId, String name, String phone) {
        Supplier supplier = get(supplierId);
        if (StringUtils.hasText(name)) {
            supplier.setName(name.trim().replaceAll("\\s+", " "));
        }
        supplier.setPhone(StringUtils.hasText(phone) ? phone.trim() : null);
        supplierRepo.save(supplier);
    }

    /**
     * One line of a supplier's statement: a purchase (net per quote) or a
     * payment (net per day). Zero nets -- a purchase fully corrected away --
     * are left out, since there's nothing left to say about them.
     */
    public record StatementLine(LocalDate date, boolean payment, Long quoteId, BigDecimal amount) {
    }

    /** Newest first. */
    public List<StatementLine> statement(Long supplierId) {
        Map<Long, BigDecimal> purchaseByQuote = new TreeMap<>();
        Map<Long, LocalDate> purchaseDate = new TreeMap<>();
        Map<LocalDate, BigDecimal> paymentByDay = new TreeMap<>();

        for (LedgerEntry entry : ledgerRepo.findBySupplierId(supplierId)) {
            if (entry.getType() == EntryType.SUPPLIER_PURCHASE) {
                purchaseByQuote.merge(entry.getQuoteId(), entry.getSignedAmount(), BigDecimal::add);
                purchaseDate.merge(entry.getQuoteId(), entry.getDate(), (a, b) -> a.isBefore(b) ? a : b);
            } else if (entry.getType() == EntryType.SUPPLIER_PAYMENT) {
                paymentByDay.merge(entry.getDate(), entry.getSignedAmount(), BigDecimal::add);
            }
        }

        List<StatementLine> lines = new ArrayList<>();
        purchaseByQuote.forEach((quoteId, net) -> {
            if (net.signum() != 0) {
                lines.add(new StatementLine(purchaseDate.get(quoteId), false, quoteId, net));
            }
        });
        paymentByDay.forEach((day, net) -> {
            if (net.signum() != 0) {
                lines.add(new StatementLine(day, true, null, net));
            }
        });
        lines.sort(Comparator.comparing(StatementLine::date).reversed()
                .thenComparing(StatementLine::payment));
        return lines;
    }
}
