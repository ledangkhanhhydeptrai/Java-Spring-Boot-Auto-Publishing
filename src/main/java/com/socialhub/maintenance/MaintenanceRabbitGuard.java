package com.socialhub.maintenance;

import org.springframework.amqp.ImmediateRequeueAmqpException;

/** Never acknowledge an unprocessed delivery simply because maintenance is active. */
public final class MaintenanceRabbitGuard {
    private MaintenanceRabbitGuard() {}
    public static MaintenanceGate.Lease enter() {
        var lease = MaintenanceGate.tryEnter();
        if (lease != null) return lease;
        try { Thread.sleep(500); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        throw new ImmediateRequeueAmqpException("SocialHub maintenance: delivery deferred");
    }
}
