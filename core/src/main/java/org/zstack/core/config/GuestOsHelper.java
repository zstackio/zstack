package org.zstack.core.config;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowire;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Configurable;
import org.zstack.core.Platform;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.schema.GuestOsCategory;
import org.zstack.core.config.schema.GuestOsCharacter;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.GLock;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.plugin.LoadedFeaturePlugin;
import org.zstack.header.core.external.plugin.FeaturePluginState;
import org.zstack.header.core.external.plugin.FeaturePluginVO;
import org.zstack.header.core.external.plugin.FeaturePluginVO_;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.header.image.GuestOsCategoryVO;
import org.zstack.header.image.GuestOsCategoryVO_;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.path.PathUtil;

import javax.xml.bind.JAXBContext;
import javax.xml.bind.Unmarshaller;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Configurable(preConstruction = true, autowire = Autowire.BY_TYPE)
public class GuestOsHelper {
    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private PluginRegistry pluginRgty;

    private static final GuestOsHelper instance = new GuestOsHelper();

    public static GuestOsHelper getInstance() {
        return instance;
    }

    private static final String GUEST_OS_CATEGORY_FILE = "guestOs/guestOsCategory.xml";
    private static final String GUEST_OS_CHARACTER_FILE = "guestOs/guestOsCharacter.xml";
    private static final Map<String, GuestOsCategory.Config> allGuestOsCategory = new ConcurrentHashMap<>();
    private static final Map<String, GuestOsCharacter.Config> allGuestOsCharacter = new ConcurrentHashMap<>();
    // those the pages offer
    private static final List<String> PLATFORMS = Arrays.asList("Linux", "Windows", "Other");

    // by plugin id, for each feature plugin loaded on this node
    private final Map<String, PluginSystems> pluginSystems = new TreeMap<>();
    private volatile Map<String, GuestOsCharacter.Config> pluginCharacters = Collections.emptyMap();

    private static class PluginSystems {
        List<GuestOsCategory.Config> categories = Collections.emptyList();
        List<GuestOsCharacter.Config> characters = Collections.emptyList();
    }

    public synchronized void initGuestOsRelatedDb() {
        initGuestOsCategory();
        initGuestOsCharacter();
    }

    public List<GuestOsCharacter.Config> getAllGuestOsCharacter() {
        List<GuestOsCharacter.Config> all = new ArrayList<>(allGuestOsCharacter.values());
        all.addAll(pluginCharacters.values());
        return all;
    }

    public GuestOsCharacter.Config getGuestOsCharacter(String architecture, String platform, String osRelease) {
        String key = characterKey(architecture, platform, osRelease);
        return allGuestOsCharacter.getOrDefault(key, pluginCharacters.get(key));
    }

    private static String characterKey(String architecture, String platform, String osRelease) {
        return String.format("%s_%s_%s", architecture, platform, osRelease);
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(File file) {
        try {
            JAXBContext context = JAXBContext.newInstance("org.zstack.core.config.schema");
            Unmarshaller unmarshaller = context.createUnmarshaller();
            return (T) unmarshaller.unmarshal(file);
        } catch (Exception e){
            throw new CloudRuntimeException(e);
        }
    }

    private void initGuestOsCharacter() {
        GuestOsCharacter configs = read(PathUtil.findFileOnClassPath(GUEST_OS_CHARACTER_FILE));
        for (GuestOsCharacter.Config config : configs.getOsInfo()) {
            validateGuestOsCharacter(config);
            allGuestOsCharacter.put(characterKey(config.getArchitecture(), config.getPlatform(), config.getOsRelease()), config);
        }
    }

    private void initGuestOsCategory() {
        GuestOsCategory configs = read(PathUtil.findFileOnClassPath(GUEST_OS_CATEGORY_FILE));
        for (GuestOsCategory.Config config : configs.getOsInfo()) {
            allGuestOsCategory.put(config.getOsRelease(), config);
            persistIfAbsent(config, Platform.getUuid());
        }

        syncPluginSystems();
    }

    private void persistIfAbsent(GuestOsCategory.Config config, String uuid) {
        if (!Q.New(GuestOsCategoryVO.class).eq(GuestOsCategoryVO_.osRelease, config.getOsRelease()).isExists()) {
            GuestOsCategoryVO vo = new GuestOsCategoryVO();
            vo.setPlatform(config.getPlatform());
            vo.setName(config.getName());
            vo.setVersion(config.getVersion());
            vo.setOsRelease(config.getOsRelease());
            vo.setUuid(uuid);
            dbf.persist(vo);
        }
    }

    /**
     * Reads the systems a feature plugin brings, in the same two files as the platform's.
     */
    public synchronized void addPluginSystems(LoadedFeaturePlugin plugin) {
        PluginSystems systems = new PluginSystems();
        for (File file : plugin.filesUnder("guestOs/")) {
            String name = "guestOs/" + file.getName();
            plugin.requireContractMinor(9, name);
            if (GUEST_OS_CATEGORY_FILE.equals(name)) {
                systems.categories = GuestOsHelper.<GuestOsCategory>read(file).getOsInfo();
            } else if (GUEST_OS_CHARACTER_FILE.equals(name)) {
                List<GuestOsCharacter.Config> characters = GuestOsHelper.<GuestOsCharacter>read(file).getOsInfo();
                systems.characters = characters == null ? Collections.emptyList() : characters;
            }
        }

        Map<String, String> platforms = new HashMap<>();
        for (GuestOsCategory.Config config : systems.categories) {
            // the lengths of the columns
            if (!fits(config.getOsRelease(), 64) || !fits(config.getName(), 32) || config.getVersion() == null
                    || config.getVersion().length() > 32 || !PLATFORMS.contains(config.getPlatform())) {
                throw new IllegalArgumentException(String.format("%s of feature plugin %s: %s needs an osRelease of at most"
                                + " 64 characters, a name and a version of at most 32, the version may be empty, and a platform of %s",
                        GUEST_OS_CATEGORY_FILE, plugin.getId(), JSONObjectUtil.toJsonString(config), PLATFORMS));
            }
            platforms.put(config.getOsRelease(), config.getPlatform());
        }
        for (GuestOsCharacter.Config config : systems.characters) {
            if (config.getPlatform() == null || !config.getPlatform().equals(platforms.get(config.getOsRelease()))) {
                throw new IllegalArgumentException(String.format("%s of feature plugin %s names %s of %s, which its %s does not have",
                        GUEST_OS_CHARACTER_FILE, plugin.getId(), config.getOsRelease(), config.getPlatform(), GUEST_OS_CATEGORY_FILE));
            }
            validateGuestOsCharacter(config);
        }
        pluginSystems.put(plugin.getId(), systems);
    }

    private static boolean fits(String value, int length) {
        return StringUtils.isNotBlank(value) && value.length() <= length;
    }

    public synchronized void removePluginSystems(String pluginId) {
        PluginSystems systems = pluginSystems.remove(pluginId);
        if (systems != null && !systems.categories.isEmpty()) {
            syncPluginSystems();
        }
    }

    // the uuid of a row tells every management node which plugin it is from
    private static String systemUuid(String pluginId, String osRelease) {
        return Platform.getUuidFromBytes((pluginId + ":" + osRelease).getBytes(StandardCharsets.UTF_8));
    }

    public synchronized void syncPluginSystems() {
        // several management nodes may load or unload a plugin at the same time
        GLock lock = new GLock(GlobalConfigConstant.LOCK, GlobalConfigConstant.LOCK_TIMEOUT_SECONDS, dbf);
        lock.lock();
        try {
            writePluginSystems();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Brings the table to the systems of the platform and those of the feature plugins loaded on this node. The platform
     * wins a name, then the first plugin. An enabled plugin that is not loaded here may run on another management node, or
     * this one is about to load it: its row stays, unless a plugin loaded here comes before it.
     */
    private void writePluginSystems() {
        Map<String, String> owners = new HashMap<>();
        Map<String, GuestOsCategory.Config> rows = new LinkedHashMap<>();
        Map<String, GuestOsCharacter.Config> characters = new HashMap<>();
        pluginSystems.forEach((id, systems) -> {
            for (GuestOsCategory.Config config : systems.categories) {
                if (!allGuestOsCategory.containsKey(config.getOsRelease())
                        && owners.putIfAbsent(config.getOsRelease(), id) == null) {
                    rows.put(systemUuid(id, config.getOsRelease()), config);
                }
            }
            for (GuestOsCharacter.Config config : systems.characters) {
                if (id.equals(owners.get(config.getOsRelease()))) {
                    characters.put(characterKey(config.getArchitecture(), config.getPlatform(), config.getOsRelease()), config);
                }
            }
        });
        pluginCharacters = characters;

        //delete release not in config
        List<GuestOsCategoryVO> others = Q.New(GuestOsCategoryVO.class)
                .notIn(GuestOsCategoryVO_.osRelease, allGuestOsCategory.keySet()).list();
        others.removeIf(vo -> rows.containsKey(vo.getUuid()));
        if (!others.isEmpty()) {
            Set<String> elsewhere = new HashSet<>(Q.New(FeaturePluginVO.class).select(FeaturePluginVO_.id)
                    .eq(FeaturePluginVO_.state, FeaturePluginState.Enabled).listValues());
            elsewhere.removeAll(pluginSystems.keySet());
            others.removeIf(vo -> elsewhere.stream().anyMatch(id -> systemUuid(id, vo.getOsRelease()).equals(vo.getUuid())
                    && id.compareTo(owners.getOrDefault(vo.getOsRelease(), id)) <= 0));
        }
        if (!others.isEmpty()) {
            SQL.New(GuestOsCategoryVO.class).in(GuestOsCategoryVO_.uuid,
                    others.stream().map(GuestOsCategoryVO::getUuid).collect(Collectors.toList())).delete();
        }

        rows.forEach((uuid, config) -> {
            persistIfAbsent(config, uuid);
            // another version of the plugin may have described it otherwise
            SQL.New(GuestOsCategoryVO.class).eq(GuestOsCategoryVO_.uuid, uuid)
                    .set(GuestOsCategoryVO_.platform, config.getPlatform())
                    .set(GuestOsCategoryVO_.name, config.getName())
                    .set(GuestOsCategoryVO_.version, config.getVersion()).update();
        });
    }

    private void validateGuestOsCharacter(GuestOsCharacter.Config config) {
        pluginRgty.getExtensionList(GuestOsExtensionPoint.class).forEach(ext -> ext.validateGuestOsCharacter(config));
    }
}
