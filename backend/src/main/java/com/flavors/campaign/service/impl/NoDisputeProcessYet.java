package com.flavors.campaign.service.impl;

import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.service.CancellationDisputeGateway;
import java.time.Instant;
import org.springframework.stereotype.Component;

/** The dispute process (EEC-54) does not exist yet: a cancellation after work started cannot be routed to it. */
@Component
class NoDisputeProcessYet implements CancellationDisputeGateway {

    @Override
    public boolean openDisputeForCancellation(Campaign campaign, long cancelledBy, Instant now) {
        return false;
    }
}
