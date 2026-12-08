package com.java.yincools.persistence;

import com.java.yincools.domain.model.QuoteItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface QuoteItemRepository extends JpaRepository<QuoteItem, Long> {

    List<QuoteItem> findByQuoteId(Long quoteId);

    /** The "database of parts" the suggestion lists grow from -- every distinct name ever typed on a quote. */
    @Query("select distinct qi.partName from QuoteItem qi order by qi.partName")
    List<String> findDistinctPartNames();

    /** Every line on every quote made on this day -- what the end-of-day cost check asks about. */
    @Query("select qi from QuoteItem qi, Quote q where qi.quoteId = q.id and q.date = :date order by q.id, qi.id")
    List<QuoteItem> findItemsQuotedOn(@Param("date") LocalDate date);

    /** Days (newest first) that still have a quote line with no actual cost answered. */
    @Query("select distinct q.date from QuoteItem qi, Quote q where qi.quoteId = q.id and qi.actualCost is null "
            + "and q.date between :start and :end order by q.date desc")
    List<LocalDate> findDatesWithUnansweredCosts(@Param("start") LocalDate start, @Param("end") LocalDate end);

    @Query("select count(qi) from QuoteItem qi, Quote q where qi.quoteId = q.id and qi.actualCost is null "
            + "and q.date between :start and :end")
    long countUnansweredCosts(@Param("start") LocalDate start, @Param("end") LocalDate end);

    /** Most recent answered cost for a part name -- shown as a "last time" hint next to the cost box. */
    Optional<QuoteItem> findTopByPartNameIgnoreCaseAndActualCostIsNotNullOrderByIdDesc(String partName);
}
