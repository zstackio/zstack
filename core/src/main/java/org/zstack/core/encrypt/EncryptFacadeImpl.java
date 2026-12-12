package org.zstack.core.encrypt;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.zstack.core.Platform;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.*;
import org.zstack.core.convert.PasswordConverter;
import org.zstack.core.convert.SpecialDataConverter;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.FeaturePluginPersistenceUnits;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SQLBatch;
import org.zstack.header.Component;
import org.zstack.header.core.encrypt.*;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.errorcode.OperationFailureException;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.CollectionUtils;
import org.zstack.utils.FieldUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.Query;
import javax.persistence.Table;
import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.zstack.core.Platform.operr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.*;

/**
 * Created by kayo on 2018/9/7.
 */
public class EncryptFacadeImpl implements EncryptFacade, Component {
    private static final CLogger logger = Utils.getLogger(EncryptFacadeImpl.class);

    public static EncryptRSA rsa = new EncryptRSA();

    private EncryptDriver encryptDriver;

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private PluginRegistry pluginRegistry;

    public static Set<Field> encryptedFields = new HashSet<>();

    // the encrypted columns of the feature plugins loaded at runtime; replaced, never changed in place, so that a walk
    // over it goes on while a plugin loads or unloads
    static volatile Set<Field> pluginEncryptedFields = new HashSet<>();

    // held by the conversion of the plugins' columns and by a plugin's columns joining or leaving it, so that a
    // plugin unloaded during that conversion leaves when it has ended
    private static final Object conversionLock = new Object();

    public static List<CovertSubClass> covertSubClasses = new ArrayList<>();

    @Override
    public String encrypt(String decryptString) {
        return encryptDriver.encrypt(decryptString);
    }

    @Override
    public String decrypt(String encryptString) {
        try {
            return encryptDriver.decrypt(encryptString);
        } catch (Exception e) {
            logger.debug(e.getMessage());
            return encryptString;
        }
    }

    @Override
    public ErrorableValue<String> encrypt(String data, String algType) {
        return encryptDriver.encrypt(data, algType);
    }

    @Override
    public ErrorableValue<String> decrypt(String data, String algType) {
        return encryptDriver.decrypt(data, algType);
    }

    private String getQuerySql(List<CovertSubClass> covertSubClasses, String className, String fieldName, String uuid) {
        List<String> whereSqlList = covertSubClasses.stream()
                .filter(subClass -> subClass.classSimpleName().equals(className) && !subClass.columnName().isEmpty())
                .map(subClass -> String.format(" %s = '%s'", subClass.columnName(), subClass.columnValue()))
                .collect(Collectors.toList());

        String querySql = String.format("select %s from %s where uuid = '%s'", fieldName, className, uuid);
        if (!whereSqlList.isEmpty()) {
            querySql = querySql + String.format(" and (%s)", whereSqlList.stream().collect(Collectors.joining(" or ")));
        }
        return querySql;
    }

    /**
     * One conversion: the pass over the platform's columns as it always was, then the feature plugins' columns, each
     * in a pass and a transaction of its own, so that a plugin's column that fails cannot fail or roll back the
     * platform's conversion; it keeps the form it had.
     */
    void convert(Consumer<Collection<Field>> pass) {
        pass.accept(encryptedFields);

        synchronized (conversionLock) {
            for (Field field : pluginEncryptedFields) {
                try {
                    inTransactionOfItsOwn(() -> pass.accept(Collections.singleton(field)));
                } catch (Throwable t) {
                    String entity = field.getDeclaringClass().getSimpleName();
                    logger.warn(String.format("the encrypted column %s.%s of feature plugin %s was not converted, its"
                            + " values keep their former form: %s", entity, field.getName(),
                            FeaturePluginPersistenceUnits.ownerOf(entity), t));
                }
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    protected void inTransactionOfItsOwn(Runnable runnable) {
        runnable.run();
    }

    private void encryptAllPassword() {
        convert(this::encryptAllPasswordInBatch);
    }

    private void encryptAllPasswordInBatch(Collection<Field> fields) {
        new SQLBatch() {
            @Override
            protected void scripts() {
                for (Field field : fields) {
                    List<String> classNames = getClassName(field, covertSubClasses);

                    for (String className : classNames) {
                        List<String> uuids = sql(String.format("select uuid from %s", className)).list();

                        for (String uuid : uuids) {
                            String querySql = getQuerySql(covertSubClasses, className, field.getName(), uuid);
                            String value = sql(querySql).find();

                            if (StringUtils.isEmpty(value)) {
                                logger.debug(String.format("encryption[className: %s, uuid: %s] value is null, skip encryption", className, uuid));
                                continue;
                            }

                            try {
                                String encryptedString = encrypt(value);

                                String sql = String.format("update %s set %s = :encrypted where uuid = :uuid", className, field.getName());

                                Query query = dbf.getEntityManager().createQuery(sql);
                                query.setParameter("encrypted", encryptedString);
                                query.setParameter("uuid", uuid);
                                query.executeUpdate();
                            } catch (Exception e) {
                                logger.debug(String.format("encrypt[className: %s, uuid: %s] error because : %s", className, uuid, e.getMessage()));
                            }
                        }
                        updateEncryptDataStateIfExists(className, field.getName(), EncryptEntityState.Encrypted);
                    }
                }
            }
        }.execute();
    }

    private void beforeRecoverDataDecryptAllPassword() {
        Map<Field, List<String>> classnameFilter = new HashMap<>();
        for (Field field : encryptedFields) {
            List<String> classNames = new ArrayList<>();

            if (field.getDeclaringClass().getAnnotation(Entity.class) != null && field.getDeclaringClass().getAnnotation(Table.class) != null) {
                classNames.add(field.getDeclaringClass().getSimpleName());
            } else {
                List<String> subClassNames = BeanUtils.reflections.getSubTypesOf(field.getDeclaringClass()).stream()
                        .filter(aClass -> aClass.getAnnotation(Entity.class) != null && aClass.getAnnotation(Table.class) != null)
                        .map(Class::getSimpleName)
                        .collect(Collectors.toList());

                classNames.addAll(subClassNames);
            }

            classnameFilter.put(field, classNames);
        }

        decryptAllPassword(classnameFilter);
    }

    private void decryptAllPassword(Map<Field, List<String>> classnameFilter) {
        convert(fields -> decryptAllPasswordInBatch(fields, classnameFilter));
    }

    private void decryptAllPasswordInBatch(Collection<Field> fields, Map<Field, List<String>> classnameFilter) {
        new SQLBatch() {
            @Override
            protected void scripts() {
                for (Field field : fields) {
                    List<CovertSubClass> covertSubClasses = new ArrayList<>();
                    List<String> classNames = classnameFilter.get(field);

                    if (classNames == null || classNames.isEmpty()) {
                        classNames = getClassName(field, covertSubClasses);
                    }

                    for (String className : classNames) {
                        List<String> uuids = sql(String.format("select uuid from %s", className)).list();

                        for (String uuid : uuids) {
                            String querySql = getQuerySql(covertSubClasses, className, field.getName(), uuid);
                            String encryptedString = sql(querySql).find();

                            if (StringUtils.isEmpty(encryptedString)) {
                                logger.debug(String.format("decryption[className: %s, uuid: %s] value is null, skip decryption", className, uuid));
                                continue;
                            }

                            try {
                                String decryptString = decrypt(encryptedString);

                                String sql = String.format("update %s set %s = :decrypted where uuid = :uuid", className, field.getName());

                                Query query = dbf.getEntityManager().createNativeQuery(sql);
                                query.setParameter("decrypted", decryptString);
                                query.setParameter("uuid", uuid);
                                query.executeUpdate();
                            } catch (Exception e) {
                                logger.debug(String.format("decrypt[className: %s, uuid: %s] password error because : %s", className, uuid, e.getMessage()));
                            }
                        }
                        updateEncryptDataStateIfExists(className, field.getName(), EncryptEntityState.NewAdded);
                    }
                }
            }
        }.execute();
    }

    private void encryptAllPasswordWithNewKey(String key) {
        convert(fields -> encryptAllPasswordWithNewKeyInBatch(fields, key));
    }

    private void encryptAllPasswordWithNewKeyInBatch(Collection<Field> fields, String key) {
        new SQLBatch() {
            @Override
            protected void scripts() {
                for (Field field : fields) {
                    List<String> classNames = getClassName(field, covertSubClasses);

                    for (String className : classNames) {
                        List<String> uuids = sql(String.format("select uuid from %s", className)).list();

                        for (String uuid : uuids) {
                            String querySql = getQuerySql(covertSubClasses, className, field.getName(), uuid);
                            String encryptedString = sql(querySql).find();

                            if (StringUtils.isEmpty(encryptedString)) {
                                logger.debug(String.format("encryptAllPasswordWithNewKey[className: %s, uuid: %s] value is null, skip encrypt", className, uuid));
                                continue;
                            }

                            try {
                                String decryptedString = decrypt(encryptedString);
                                ErrorableValue<String> encrypt = encrypt(decryptedString, key);
                                if (encrypt.error != null) {
                                    logger.error(String.format("Encryption error : %s", encrypt.error));
                                    throw new OperationFailureException(operr(ORG_ZSTACK_CORE_ENCRYPT_10000, "Encryption error : %s", encrypt.error));
                                }

                                String sql = String.format("update %s set %s = :encrypted where uuid = :uuid", className, field.getName());

                                Query query = dbf.getEntityManager().createQuery(sql);
                                query.setParameter("encrypted", encrypt.result);
                                query.setParameter("uuid", uuid);
                                query.executeUpdate();
                            } catch (Exception e) {
                                logger.debug(String.format("decrypt[className: %s, uuid: %s] origin password error because : %s", className, uuid, e.getMessage()));
                            }
                        }
                    }
                }
            }
        }.execute();
    }

    private static boolean isEncryptedField(Field field) {
        Convert convert = field.getAnnotation(Convert.class);
        return convert != null && (convert.converter().equals(PasswordConverter.class) ||
                convert.converter().equals(SpecialDataConverter.class));
    }

    private void collectAllEncryptPassword() {
        Set<Field> fields = Platform.getReflections().getFieldsAnnotatedWith(Convert.class);

        encryptedFields = fields.stream()
                .filter(EncryptFacadeImpl::isEncryptedField)
                .collect(Collectors.toSet());
        for (Field field : encryptedFields) {
            getCovertSubClassList(field);
        }
    }

    /**
     * The encrypted columns of a feature plugin's entities, which the conversions find as the platform's own: declared
     * by the entity itself, annotated @Entity and @Table without other names (the conversions name the entity and the
     * table by its simple name), keyed by its uuid.
     */
    private static Set<Field> pluginColumns(Collection<Class<?>> entities) {
        Set<Field> fields = new HashSet<>();
        for (Class<?> entity : entities) {
            Entity e = entity.getAnnotation(Entity.class);
            Table t = entity.getAnnotation(Table.class);
            boolean named = e != null && t != null && isDefaultName(e.name(), entity) && isDefaultName(t.name(), entity);
            for (Field field : FieldUtils.getAllFields(entity)) {
                if (!isEncryptedField(field)) {
                    continue;
                }
                if (!named || field.getDeclaringClass() != entity || FieldUtils.getField("uuid", entity) == null) {
                    logger.warn(String.format("the encrypted column %s of %s is not converted when the encryption"
                            + " setting or key changes: it must be declared by the entity class itself, annotated"
                            + " @Entity and @Table without another name, with a uuid field", field.getName(),
                            entity.getName()));
                    continue;
                }
                fields.add(field);
            }
        }
        return fields;
    }

    private static boolean isDefaultName(String name, Class<?> entity) {
        return name.isEmpty() || name.equals(entity.getSimpleName());
    }

    /**
     * The encrypted columns of the entities of a feature plugin loaded at runtime join the conversions.
     */
    public static void addPluginEntities(Collection<Class<?>> entities) {
        Set<Field> fields = pluginColumns(entities);
        if (fields.isEmpty()) {
            return;
        }
        synchronized (conversionLock) {
            Set<Field> all = new HashSet<>(pluginEncryptedFields);
            all.addAll(fields);
            pluginEncryptedFields = all;
        }
    }

    /**
     * The encrypted columns of an unloaded feature plugin's entities leave the conversions, once a running one ends.
     */
    public static void removePluginEntities(Collection<Class<?>> entities) {
        Set<Field> fields = pluginColumns(entities);
        if (fields.isEmpty()) {
            return;
        }
        synchronized (conversionLock) {
            Set<Field> all = new HashSet<>(pluginEncryptedFields);
            all.removeAll(fields);
            pluginEncryptedFields = all;
        }
    }

    private void initEncryptDriver() {
        String driverType = EncryptGlobalConfig.ENCRYPT_DRIVER.value();
        EncryptDriver encryptDriver = findEncryptDriver(driverType);
        if (encryptDriver != null) {
            this.encryptDriver = encryptDriver;
            logger.debug(String.format("New encrypt driver: %s is included by driver class: %s", driverType, encryptDriver.getClass().getCanonicalName()));
            return;
        }

        throw new CloudRuntimeException(String.format("No matched encrypt driver[type:%s] can be found", driverType));
    }

    private EncryptDriver findEncryptDriver(String driverType) {
        return pluginRegistry.getExtensionList(EncryptDriver.class).stream()
                .filter(driver -> driverType.equals(driver.getDriverType().toString()) ||
                        (driver.getDriverTypes() != null && driver.getDriverTypes().contains(driverType)))
                .findFirst()
                .orElseGet(() -> {
                    logger.error(String.format("No matched encrypt driver[type:%s] can be found", driverType));
                    return null;
                });
    }

    public void installGlobalConfigUpdateHooks() {
        EncryptGlobalConfig.ENCRYPT_DRIVER.installUpdateExtension((oldConfig, newConfig) -> {
            String updatedToDriverType = newConfig.value();
            EncryptDriver encryptDriver = findEncryptDriver(updatedToDriverType);
            if (encryptDriver != null) {
                logger.debug(String.format("New encrypt driver: %s is included by driver class: %s", updatedToDriverType, encryptDriver.getClass().getCanonicalName()));
                this.encryptDriver = encryptDriver;
            } else {
                logger.error(String.format("No matched encrypt driver[type:%s] can be found", updatedToDriverType));
            }
        });

        EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.installLocalBeforeUpdateExtension(new GlobalConfigBeforeUpdateExtensionPoint() {
            @Override
            public void beforeUpdateExtensionPoint(GlobalConfig oldConfig, String newValue) {
                // avoid encrypt twice need to do synchronized encrypted(decrypted)
                // e.g. use javax.persistence.Query set password to update encrypt password
                // when PasswordConverter check this value is true the password will be encrypt
                // again before persist, so this beforeUpdateExtension is necessary
                if (PasswordEncryptType.LocalEncryption.toString().equals(newValue)
                        || PasswordEncryptType.SecurityResourceEncryption.toString().equals(newValue)) {
                    encryptAllPassword();
                }
            }
        });

        EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.installLocalUpdateExtension(new GlobalConfigUpdateExtensionPoint() {
            @Override
            public void updateGlobalConfig(GlobalConfig oldConfig, GlobalConfig newConfig) {
                if (PasswordEncryptType.None.toString().equals(newConfig.value())) {
                    decryptAllPassword(new HashMap<>());
                }
            }
        });

        EncryptGlobalConfig.ENCRYPT_ALGORITHM.installUpdateExtension(new GlobalConfigUpdateExtensionPoint() {
            @Override
            public void updateGlobalConfig(GlobalConfig oldConfig, GlobalConfig newConfig) {
                String key = newConfig.value(String.class);
                encryptAllPasswordWithNewKey(key);
                try {
                    rsa.updateKey(key);
                } catch (Exception e) {
                    logger.debug("update key in encryptrsa error");
                    logger.debug(String.format("error is : %s",e.getMessage()));
                }
            }
        });
    }

    protected void handleNewAddedEncryptEntity() {
        if (PasswordEncryptType.None.toString().equals(EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.value())) {
            return;
        }

        List<EncryptEntityMetadataVO> metadataVOList = Q.New(EncryptEntityMetadataVO.class)
                .eq(EncryptEntityMetadataVO_.state, EncryptEntityState.NewAdded)
                .list();

        new SQLBatch() {
            @Override
            protected void scripts() {
                for (EncryptEntityMetadataVO metadata : metadataVOList) {
                    // do encrypt
                    long count = SQL.New(String.format("select count(1) from %s", metadata.getEntityName()), Long.class).find();
                    metadata.setState(EncryptEntityState.Encrypting);
                    metadata = dbf.updateAndRefresh(metadata);
                    String className = metadata.getEntityName();
                    String fieldName = metadata.getColumnName();
                    sql(String.format("select uuid from %s", metadata.getEntityName()), String.class)
                            .limit(1000)
                            .paginate(count, (List<String> uuids) -> {
                                for (String uuid : uuids) {
                                    String querySql = getQuerySql(covertSubClasses, className, fieldName, uuid);
                                    String value = sql(querySql).find();

                                    if (StringUtils.isEmpty(value)){
                                        logger.debug(String.format("EncryptEntityMetadata[className: %s, uuid: %s] value is null, skip encrypt", className, uuid));
                                        continue;
                                    }

                                    try {
                                        // If part of the data has been encrypted, first decrypt all the data before encrypting
                                        String decryptedString = decrypt(value);
                                        String encryptedString = encrypt(decryptedString);

                                        String sql = String.format("update %s set %s = :encrypted where uuid = :uuid", className, fieldName);

                                        // need to use createNativeQuery. if use createQuery, it will be encrypted again after inserting into db
                                        Query query = dbf.getEntityManager().createNativeQuery(sql);
                                        query.setParameter("encrypted", encryptedString);
                                        query.setParameter("uuid", uuid);
                                        query.executeUpdate();
                                    } catch (Exception e) {
                                        logger.debug(String.format("EncryptEntityMetadata[className: %s, uuid: %s] error because : %s", className, uuid, e.getMessage()));
                                    }
                                }

                            });
                    metadata.setState(EncryptEntityState.Encrypted);
                    dbf.updateAndRefresh(metadata);
                }
            }
        }.execute();
    }

    private void getCovertSubClassList(Field field) {
        if (field.getDeclaringClass().getAnnotation(CovertSubClasses.class) != null) {
            covertSubClasses.addAll(Arrays.asList(field.getDeclaringClass().getAnnotation(CovertSubClasses.class).value()));
        }

	    List<CovertSubClass> subClassNames = BeanUtils.reflections.getSubTypesOf(field.getDeclaringClass()).stream()
			    .filter(aClass -> aClass.getAnnotation(CovertSubClasses.class) != null)
			    .map(subClass -> subClass.getAnnotation(CovertSubClasses.class).value())
			    .flatMap(Arrays::stream).collect(Collectors.toList());
        covertSubClasses.addAll(subClassNames);
    }

    private List<String> getClassName(Field field, List<CovertSubClass> covertSubClasses) {
        List<String> classNames = new ArrayList<>();
        if (covertSubClasses == null || covertSubClasses.isEmpty()) {
            getCovertSubClassList(field);
        }

        if (field.getDeclaringClass().getAnnotation(Entity.class) != null && field.getDeclaringClass().getAnnotation(Table.class) != null) {
            classNames.add(field.getDeclaringClass().getSimpleName());
        } else {
            List<String> subClassNames = BeanUtils.reflections.getSubTypesOf(field.getDeclaringClass()).stream()
                    .filter(aClass -> aClass.getAnnotation(Entity.class) != null && aClass.getAnnotation(Table.class) != null)
                    .map(Class::getSimpleName)
                    .collect(Collectors.toList());

            List<String> filterClassName = covertSubClasses.stream().map(CovertSubClass::classSimpleName).collect(Collectors.toList());
            List<String> covertSubClassNames = subClassNames.stream().filter(filterClassName::contains).collect(Collectors.toList());
            classNames.addAll(covertSubClassNames.isEmpty() ? subClassNames : covertSubClassNames);
        }

        return classNames;
    }

    private void collectEncryptEntityMetadata() {
        for (Field field : encryptedFields) {
            List<String> classNames = getClassName(field, covertSubClasses);

            for (String className : classNames) {
                createIfNotExists(className, field.getName());
            }
        }
    }

    private void createIfNotExists(String entity, String column) {
        if (Q.New(EncryptEntityMetadataVO.class)
                .eq(EncryptEntityMetadataVO_.entityName, entity)
                .eq(EncryptEntityMetadataVO_.columnName, column)
                .isExists()) {
            return;
        }

        EncryptEntityMetadataVO metadataVO = new EncryptEntityMetadataVO();
        metadataVO.setColumnName(column);
        metadataVO.setEntityName(entity);
        metadataVO.setState(EncryptEntityState.NewAdded);
        dbf.persist(metadataVO);
    }

    @Override
    public void updateEncryptDataStateIfExists(String entity, String column, EncryptEntityState state) {
        String sql = String.format("update EncryptEntityMetadataVO set state = :state where columnName = :columnName and entityName = :entityName");
        Query query = dbf.getEntityManager().createQuery(sql);
        query.setParameter("state", state);
        query.setParameter("entityName", entity);
        query.setParameter("columnName", column);
        query.executeUpdate();
    }

    @Override
    public List<EncryptedFieldBundle> getIntegrityEncryptionBundle() {
        List<EncryptedFieldBundle> fieldBundles = new ArrayList<>();
        return fieldBundles;
    }

    private EncryptedFieldBundle getSm4EncryptedFieldBundle(String className, String columnName) {
        EncryptedFieldBundle encryptedFieldBundle = new EncryptedFieldBundle();
        encryptedFieldBundle.setEncryptedColumn(columnName);
        encryptedFieldBundle.setEncryptedType(EncryptType.SM4.toString());
        encryptedFieldBundle.setEncryptedClass(className);
        return encryptedFieldBundle;
    }
    @Override
    public List<EncryptedFieldBundle> getConfidentialityEncryptionBundle() {
        List<EncryptedFieldBundle> fieldBundles = new ArrayList<>();

        Set<Field> fields = new HashSet<>(encryptedFields);
        fields.addAll(pluginEncryptedFields);
        fields.forEach(field -> {
            // all VO
            if (field.getDeclaringClass().getAnnotation(Entity.class) != null && field.getDeclaringClass().getAnnotation(Table.class) != null) {
                fieldBundles.add(getSm4EncryptedFieldBundle(field.getDeclaringClass().getSimpleName(), field.getName()));
                return;
            }

            // is sub VO and has CovertSubClass annotation
            List<CovertSubClass> subCovertSubClasss = BeanUtils.reflections.getSubTypesOf(field.getDeclaringClass()).stream()
                    .filter(aClass -> aClass.getAnnotation(CovertSubClasses.class) != null)
                    .map(subClass -> subClass.getAnnotation(CovertSubClasses.class).value())
                    .flatMap(Arrays::stream).collect(Collectors.toList());
            if (!subCovertSubClasss.isEmpty()) {
                subCovertSubClasss.forEach(subCovertSubClass -> {
                    EncryptedFieldBundle encryptedFieldBundle = getSm4EncryptedFieldBundle(field.getDeclaringClass().getSimpleName(), field.getName());
                    encryptedFieldBundle.setEncryptedClass(((CovertSubClass) subCovertSubClass).classSimpleName());
                    encryptedFieldBundle.setConditionKey(((CovertSubClass) subCovertSubClass).columnName());
                    encryptedFieldBundle.setConditionValue(((CovertSubClass) subCovertSubClass).columnValue());
                    fieldBundles.add(encryptedFieldBundle);
                });
                return;
            }

            // all AO
            List<String> subClassNames = BeanUtils.reflections.getSubTypesOf(field.getDeclaringClass()).stream()
                    .filter(aClass -> aClass.getAnnotation(Entity.class) != null && aClass.getAnnotation(Table.class) != null)
                    .map(Class::getSimpleName)
                    .collect(Collectors.toList());
            for (String subClassName : subClassNames) {
                fieldBundles.add(getSm4EncryptedFieldBundle(subClassName, field.getName()));
            }
        });

        return fieldBundles;
    }

    private void removeConvertRecoverData() {
        if (Q.New(EncryptEntityMetadataVO.class)
                .isExists()) {
            return;
        }

        if (PasswordEncryptType.None.toString().equals(EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.value())) {
            return;
        }

        beforeRecoverDataDecryptAllPassword();
    }

    protected void handleNeedDecryptEntity() {
        if (PasswordEncryptType.None.toString().equals(EncryptGlobalConfig.ENABLE_PASSWORD_ENCRYPT.value())) {
            return;
        }

        List<EncryptEntityMetadataVO> metadataVOList = Q.New(EncryptEntityMetadataVO.class)
                .eq(EncryptEntityMetadataVO_.state, EncryptEntityState.NeedDecrypt)
                .list();

        new SQLBatch() {
            @Override
            protected void scripts() {
                for (EncryptEntityMetadataVO metadata : metadataVOList) {
                    long count = SQL.New(String.format("select count(1) from %s", metadata.getEntityName()), Long.class).find();
                    String className = metadata.getEntityName();
                    String fieldName = metadata.getColumnName();
                    sql(String.format("select uuid from %s", metadata.getEntityName()), String.class)
                            .limit(1000)
                            .paginate(count, (List<String> uuids) -> {
                                for (String uuid : uuids) {
                                    String querySql = String.format("select %s from %s where uuid = '%s'", fieldName, className, uuid);
                                    String value = sql(querySql).find();

                                    if (StringUtils.isEmpty(value)) {
                                        logger.debug(String.format("DecryptEntity[className: %s, uuid: %s] value is null, skip decrypt", className, uuid));
                                        continue;
                                    }

                                    try {
                                        String decryptedString = decrypt(value);
                                        String sql = String.format("update %s set %s = :decrypted where uuid = :uuid", className, fieldName);
                                        Query query = dbf.getEntityManager().createQuery(sql);
                                        query.setParameter("decrypted", decryptedString);
                                        query.setParameter("uuid", uuid);
                                        query.executeUpdate();
                                    } catch (Exception e) {
                                        logger.debug(String.format("handleNeedDecryptEntity[className: %s, uuid: %s] error because : %s", className, uuid, e.getMessage()));

                                    }
                                }

                            });
                    dbf.remove(metadata);
                }
            }
        }.execute();
    }

    @Override
    public boolean start() {
        initEncryptDriver();
        collectAllEncryptPassword();
        installGlobalConfigUpdateHooks();
        removeConvertRecoverData();
        collectEncryptEntityMetadata();
        handleNeedDecryptEntity();
        handleNewAddedEncryptEntity();
        return true;
    }

    @Override
    public boolean stop() {
        return true;
    }
}
