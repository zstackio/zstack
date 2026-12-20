package org.zstack.compute.allocator;

import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.header.allocator.AbstractHostSortorFlow;

import java.util.List;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class SoftAvoidHostSortFlow extends AbstractHostSortorFlow {
    @Autowired
    private HostCandidateFilterAdapter pluginHosts;

    @Override
    public void sort() {
        subCandidates.clear();
        subCandidates.addAll(candidates);

        List<String> softAvoidHosts = spec.getSoftAvoidHostUuids();
        boolean avoid = softAvoidHosts != null && !softAvoidHosts.isEmpty();
        if (avoid) {
            subCandidates.removeIf(inv -> softAvoidHosts.contains(inv.getUuid()));
        }
        int nextTier = pluginHosts.prefer(subCandidates, spec);
        if (!avoid && nextTier == 0) {
            return;
        }
        candidates.removeAll(subCandidates);
        candidates.addAll(0, subCandidates);
        if (nextTier > 0 && nextTier < subCandidates.size()) {
            // Keep the other candidates in the reservation list as fallbacks.
            subCandidates.subList(nextTier, subCandidates.size()).clear();
        }
    }

    @Override
    public boolean skipNext() {
        return false;
    }
}
