package com.glr.deenwallet.safety;

import org.springframework.data.jpa.repository.JpaRepository;

/** Database access for the single money_safety row. */
public interface MoneySafetyRepository extends JpaRepository<MoneySafety, Short> {
}
