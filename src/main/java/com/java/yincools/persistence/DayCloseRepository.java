package com.java.yincools.persistence;

import com.java.yincools.domain.model.DayClose;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;

public interface DayCloseRepository extends JpaRepository<DayClose, LocalDate> {
}
