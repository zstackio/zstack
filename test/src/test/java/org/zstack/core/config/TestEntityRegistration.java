package org.zstack.core.config;

import org.junit.Test;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.utils.BeanUtils;

import javax.persistence.Entity;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.assertTrue;

/**
 * An entity is known to a running management node only when its persistence unit lists it: the war carries
 * premium's conf/persistence.xml in place of the platform's (build/pom.xml), an open-source build the platform's. The
 * unit tests replace the persistence layer, so an unlisted entity passes them and fails on a node (its static
 * metamodel stays null). Every entity of the plugin framework and of the settings code is listed in each file.
 */
public class TestEntityRegistration {
    private static final List<String> PACKAGES = Arrays.asList("org.zstack.core.config.", "org.zstack.core.plugin.",
            "org.zstack.header.core.external.plugin.", "org.zstack.header.plugin.");

    @Test
    public void everyEntityOfThePluginFrameworkAndTheSettingsIsInEachPersistenceUnit() throws Exception {
        Set<Class<?>> entities = BeanUtils.reflections.getTypesAnnotatedWith(Entity.class).stream()
                .filter(c -> c.isAnnotationPresent(Entity.class))
                .filter(c -> PACKAGES.stream().anyMatch(p -> c.getName().startsWith(p)))
                .collect(Collectors.toSet());
        // the scan sees the entities at all
        assertTrue(entities.toString(), entities.contains(GlobalConfigVO.class));
        assertTrue(entities.toString(), entities.contains(FeaturePluginVO.class));

        List<File> units = new ArrayList<>();
        units.add(new File("../conf/persistence.xml"));
        // the war's own, in a checkout with premium
        File premium = new File("../premium/conf/persistence.xml");
        if (premium.exists()) {
            units.add(premium);
        }
        for (File unit : units) {
            String xml = new String(Files.readAllBytes(unit.toPath()), StandardCharsets.UTF_8);
            List<String> missing = entities.stream().map(Class::getName)
                    .filter(n -> !xml.contains("<class>" + n + "</class>")).sorted().collect(Collectors.toList());
            assertTrue(unit + " does not list " + missing, missing.isEmpty());
        }
    }
}
