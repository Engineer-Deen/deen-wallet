package com.glr.deenwallet.pawapay;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface AbroadFundMoveRepository extends JpaRepository<AbroadFundMove, UUID> {

    List<AbroadFundMove> findAllByOrderByCreatedAtDesc(Pageable page);

    @Query("SELECT COALESCE(SUM(m.amountMinor), 0) FROM AbroadFundMove m")
    long totalMoved();
}
