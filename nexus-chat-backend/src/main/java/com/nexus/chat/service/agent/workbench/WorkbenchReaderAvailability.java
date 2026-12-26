package com.nexus.chat.service.agent.workbench;

import java.time.ZoneId;

/** Invalid new-reader settings do not prevent ordinary/legacy beans from booting. */
public record WorkbenchReaderAvailability(boolean ready,String reason,ZoneId storageZone,int resultBytes) {
    public void requireReady(){if(!ready)throw WorkbenchException.unavailable(reason);}
}
