package com.glr.deenwallet.pawapay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Log of pawaPay webhook events; {@code existsByEventKey} lets the handler skip an event it already processed. */
public interface PawaPayEventRepository extends JpaRepository<PawaPayEvent, UUID> {
    boolean existsByEventKey(String eventKey);
}
