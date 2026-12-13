package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;

/** Marks a day's end-of-day close as finished, so the 4pm-9am banner stops asking about it. */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class DayClose {

    @Id
    private LocalDate date;

    private Instant completedAt;
}
