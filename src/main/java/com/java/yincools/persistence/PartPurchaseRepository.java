package com.java.yincools.persistence;

import com.java.yincools.domain.model.PartPurchase;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface PartPurchaseRepository extends JpaRepository<PartPurchase, Long> {

    List<PartPurchase> findByJobIdOrderByIdAsc(Long jobId);

    Optional<PartPurchase> findFirstByQuoteItemId(Long quoteItemId);

    List<PartPurchase> findBySupplierIdAndDate(Long supplierId, LocalDate date);

    List<PartPurchase> findByDateOrderByIdAsc(LocalDate date);

    List<PartPurchase> findBySupplierIdOrderByDateDescIdAsc(Long supplierId);

    /** Most recent purchase of a part by name -- the "last time: NGN X from Y" hint. */
    Optional<PartPurchase> findFirstByPartNameIgnoreCaseOrderByIdDesc(String partName);
}
