package com.glr.deenwallet.pawapay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AbroadRateRepository extends JpaRepository<AbroadRate, String> {

    List<AbroadRate> findAllByOrderByCurrencyAsc();
}
