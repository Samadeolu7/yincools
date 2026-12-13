package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.LedgerEntry;
import com.java.yincools.domain.model.PartPurchase;
import com.java.yincools.persistence.PartPurchaseRepository;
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
import java.util.HashMap;
import java.util.TreeSet;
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
    private final PartPurchaseRepository partPurchaseRepo;
    private final String creditSupplierName;

    public SupplierService(SupplierRepository supplierRepo, LedgerRepository ledgerRepo, LedgerService ledgerService,
                           PartPurchaseRepository partPurchaseRepo,
                           @Value("${app.credit-supplier.name:}") String creditSupplierName) {
        this.supplierRepo = supplierRepo;
        this.ledgerRepo = ledgerRepo;
        this.ledgerService = ledgerService;
        this.partPurchaseRepo = partPurchaseRepo;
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
     * One day of a supplier's statement: what was bought from them (with
     * the parts behind it) and what was paid them. Days where both net to
     * zero are left out.
     */
    public record StatementDay(LocalDate date, BigDecimal bought, BigDecimal paid, List<PartPurchase> parts) {
    }

    /** Newest first. */
    public List<StatementDay> statement(Long supplierId) {
        Map<LocalDate, BigDecimal> bought = new TreeMap<>(Comparator.reverseOrder());
        Map<LocalDate, BigDecimal> paid = new TreeMap<>(Comparator.reverseOrder());
        for (LedgerEntry entry : ledgerRepo.findBySupplierId(supplierId)) {
            if (entry.getType() == EntryType.SUPPLIER_PURCHASE) {
                bought.merge(entry.getDate(), entry.getSignedAmount(), BigDecimal::add);
            } else if (entry.getType() == EntryType.SUPPLIER_PAYMENT) {
                paid.merge(entry.getDate(), entry.getSignedAmount(), BigDecimal::add);
            }
        }
        Map<LocalDate, List<PartPurchase>> partsByDay = new HashMap<>();
        partPurchaseRepo.findBySupplierIdOrderByDateDescIdAsc(supplierId)
                .forEach(p -> partsByDay.computeIfAbsent(p.getDate(), d -> new ArrayList<>()).add(p));

        Set<LocalDate> days = new TreeSet<>(Comparator.reverseOrder());
        days.addAll(bought.keySet());
        days.addAll(paid.keySet());
        List<StatementDay> result = new ArrayList<>();
        for (LocalDate day : days) {
            BigDecimal b = bought.getOrDefault(day, BigDecimal.ZERO);
            BigDecimal p = paid.getOrDefault(day, BigDecimal.ZERO);
            if (b.signum() != 0 || p.signum() != 0) {
                result.add(new StatementDay(day, b, p, partsByDay.getOrDefault(day, List.of())));
            }
        }
        return result;
    }
}
