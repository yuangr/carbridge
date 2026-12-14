// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.concurrent.atomic.AtomicReference;

/** Only a synchronized connection may claim the one identity-diagnostic session. */
public final class SessionSelection {
    public enum Direction { INCOMING, OUTGOING }
    private final AtomicReference<Direction> winner=new AtomicReference<>();
    public boolean claim(Direction direction){
        if(direction==null)throw new IllegalArgumentException("direction required");
        return winner.compareAndSet(null,direction);
    }
    public boolean outgoing(){return winner.get()==Direction.OUTGOING;}
    public boolean incoming(){return winner.get()==Direction.INCOMING;}
}
