package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** Gives an agent code to every agent who signed up before codes existed. Runs at start-up and does nothing once everyone has one. */
@Component
public class AgentCodeBackfill {

    private static final Logger log = LoggerFactory.getLogger(AgentCodeBackfill.class);

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;

    public AgentCodeBackfill(TransactionTemplate tx) {
        this.tx = tx;
    }

    private void give(Object userId) {
        Query update = em.createNativeQuery("UPDATE agent_profiles SET agent_code = :code WHERE user_id = :agent AND agent_code IS NULL");
        update.setParameter("code", AgentCodes.next(em));
        update.setParameter("agent", userId);
        update.executeUpdate();
    }

    @EventListener(ApplicationReadyEvent.class)
    @SuppressWarnings("unchecked")
    public void assign() {
        try {
            List<Object> ids = tx.execute(s -> em.createNativeQuery("SELECT user_id FROM agent_profiles WHERE agent_code IS NULL").getResultList());
            if (ids == null) return;
            for (Object id : ids) {
                try {
                    tx.executeWithoutResult(s -> give(id));
                } catch (RuntimeException e) {
                    log.warn("Could not give agent {} a code: {}", id, e.getMessage());
                }
            }
            if (!ids.isEmpty()) log.info("Gave {} agents a code", ids.size());
        } catch (RuntimeException e) {
            log.warn("Agent code backfill skipped: {}", e.getMessage());
        }
    }
}
