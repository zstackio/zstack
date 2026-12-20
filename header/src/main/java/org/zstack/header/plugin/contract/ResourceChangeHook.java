package org.zstack.header.plugin.contract;

import org.zstack.header.plugin.sdk.PluginSdk;

import java.util.List;

/**
 * An asynchronous invalidation on the writing node after a platform resource transaction commits.
 * Re-read current state before acting. A write can be part of a longer job that later compensates it.
 * A bulk removal reports the requested IDs, including resources that may already be gone.
 */
@PluginSdk(since = "1.4")
public interface ResourceChangeHook {
    enum Change { CREATE, UPDATE, DELETE }

    /** Exact platform ResourceVO entity names (e.g. ClusterVO), read once at plugin load. */
    List<String> resourceTypes();

    void changed(String resourceType, String resourceUuid, Change change);
}
