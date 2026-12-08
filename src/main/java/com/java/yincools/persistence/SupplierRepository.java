package com.java.yincools.persistence;

import com.java.yincools.domain.model.Supplier;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SupplierRepository extends JpaRepository<Supplier, Long> {

    Optional<Supplier> findFirstByNameIgnoreCase(String name);

    List<Supplier> findAllByOrderByNameAsc();
}
