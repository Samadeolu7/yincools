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

    /** Undecided quotes -- not converted, not declined -- for "who went ahead?". */
    List<Quote> findByConvertedToJobIdIsNullAndDeclinedOnIsNullAndDateBetweenOrderByDateDescIdDesc(LocalDate start, LocalDate end);

    Optional<Quote> findFirstByConvertedToJobId(Long jobId);

    List<Quote> findByConvertedToJobIdIsNotNullAndDateBetween(LocalDate from, LocalDate to);

    long countByDate(LocalDate date);
}
