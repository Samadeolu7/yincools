package com.java.yincools.persistence;

import com.java.yincools.domain.model.Quote;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface QuoteRepository extends JpaRepository<Quote, Long> {

    List<Quote> findTop20ByConvertedToJobIdIsNullOrderByIdDesc();

    List<Quote> findByDateBetweenOrderByDateDescIdDesc(LocalDate start, LocalDate end);

    Optional<Quote> findByClientId(String clientId);
}
