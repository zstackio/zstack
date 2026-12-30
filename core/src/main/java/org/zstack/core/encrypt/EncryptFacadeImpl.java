package org.zstack.core.encrypt;

import org.apache.commons.lang.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.zstack.core.Platform;
import org.zstack.core.componentloader.PluginRegistry;
import org.zstack.core.config.*;
import org.zstack.core.convert.PasswordConverter;
import org.zstack.core.convert.SpecialDataConverter;
import org.zstack.core.db.DatabaseFacade;
import org.zstack.core.db.Q;
import org.zstack.core.db.SQL;
import org.zstack.core.db.SQLBatch;
import org.zstack.header.Component;
import org.zstack.header.core.encrypt.*;
import org.zstack.header.errorcode.ErrorableValue;
import org.zstack.header.exception.CloudRuntimeException;
import org.zstack.utils.BeanUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.logging.CLogger;

import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.LockModeType;
import javax.persistence.Query;
import javax.persistence.Table;
import java.lang.reflect.Field;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static org.zstack.core.encrypt.EncryptGlobalConfig.*;

/**
 * Created by kayo on 2018/9/7.
 */
public class EncryptFacadeImpl implements EncryptFacade, Component {
    private static final CLogger logger = Utils.getLogger(EncryptFacadeImpl.class);

    public static EncryptRSA rsa = new EncryptRSA();

    private volatile EncryptDriver encryptDriver;

    @Autowired
    private DatabaseFacade dbf;
    @Autowired
    private PluginRegistry pluginRegistry;

    public static Set<Field> encryptedFields = new HashSet<>();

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

    private UnaryOperator<String> verifiedEncryptor(UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        return plain -> {
            String encrypted = encrypt.apply(plain);
            if (StringUtils.isEmpty(encrypted) || encrypted.equals(plain) || !plain.equals(decrypt.apply(encrypted))) {
                throw new GlobalConfigException("Failed to verify encrypted field before storage");
            }
            return encrypted;
        };
    }

    private void convertStoredFields(UnaryOperator<String> decrypt, UnaryOperator<String> encrypt) {
        for (Field field : encryptedFields) {
            for (String entity : getClassName(field, covertSubClasses)) {
                String column = field.getName();
                String criteria = covertSubClasses.stream()
                        .filter(sub -> sub.classSimpleName().equals(entity) && !sub.columnName().isEmpty())
                        .map(sub -> String.format("`%s` = '%s'", sub.columnName(), sub.columnValue()))
                        .collect(Collectors.joining(" or "));
                // Native reads and writes bypass the JPA converter while the old mode is still active.
                String select = String.format("select uuid, `%s` from `%s` where uuid > :cursor", column, entity)
                        + (criteria.isEmpty() ? "" : " and (" + criteria + ")")
                        + " order by uuid limit 500 for update";
                String update = String.format("update `%s` set `%s` = :value where uuid = :uuid", entity, column);
                String cursor = "";
                while (true) {
                    List<Object[]> rows = dbf.getEntityManager().createNativeQuery(select)
                            .setParameter("cursor", cursor).getResultList();
                    if (rows.isEmpty()) {
                        break;
                    }
                    for (Object[] row : rows) {
                        cursor = (String) row[0];
                        String value = (String) row[1];
                        if (StringUtils.isEmpty(value)) {
                            continue;
                        }
                        String plain = decrypt == null ? value : decrypt.apply(value);
                        if (StringUtils.isEmpty(plain) || (decrypt != null && plain.equals(value))) {
                            throw new GlobalConfigException("Failed to decrypt field " + entity + "." + column);
                        }
                        String converted = encrypt == null ? plain : encrypt.apply(plain);
                        dbf.getEntityManager().createNativeQuery(update)
                                .setParameter("value", converted).setParameter("uuid", cursor).executeUpdate();
                    }
                }
                updateEncryptDataStateIfExists(entity, column, encrypt == null ? EncryptEntityState.NewAdded : EncryptEntityState.Encrypted);
            }
        }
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
        new SQLBatch() {
            @Override
            protected void scripts() {
                for (Field field : encryptedFields) {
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

    private void collectAllEncryptPassword() {
        Set<Field> fields = Platform.getReflections().getFieldsAnnotatedWith(Convert.class);

        encryptedFields = fields.stream()
                .filter(field -> field.getAnnotation(Convert.class).converter().equals(PasswordConverter.class) ||
                        field.getAnnotation(Convert.class).converter().equals(SpecialDataConverter.class))
                .collect(Collectors.toSet());
        for (Field field : encryptedFields) {
            getCovertSubClassList(field);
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

    @Override
    public BiFunction<String, String, ErrorableValue<String>> encryptorForDriver(String driverType) {
        return requireEncryptDriver(driverType)::encrypt;
    }

    @Override
    public BiFunction<String, String, ErrorableValue<String>> decryptorForDriver(String driverType) {
        return requireEncryptDriver(driverType)::decrypt;
    }

    private EncryptDriver requireEncryptDriver(String type) {
        EncryptDriver driver = findEncryptDriver(type);
        if (driver == null) {
            throw new CloudRuntimeException(String.format("No matched encrypt driver[type:%s] can be found", type));
        }
        return driver;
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

    private void installTransactionalUpdateExecutor(GlobalConfig config) {
        config.installLocalUpdateExecutor((value, apiCall) -> {
            String target = Objects.toString(value, null);
            new SQLBatch() {
                @Override
                protected void scripts() {
                    String current = lockAndReadSettings(dbf, LockModeType.PESSIMISTIC_WRITE).get(config.getName());
                    if (!Objects.equals(current, target)) {
                        config.updateValueInCurrentTransaction(target);
                    }
                }
            }.execute();
        });
    }

    public void installGlobalConfigUpdateHooks() {
        installTransactionalUpdateExecutor(ENABLE_PASSWORD_ENCRYPT);
        installTransactionalUpdateExecutor(ENCRYPT_DRIVER);
        installTransactionalUpdateExecutor(ENCRYPT_ALGORITHM);

        ENABLE_PASSWORD_ENCRYPT.installLocalBeforeUpdateExtension((old, mode) -> {
            String type = lockAndReadSettings(dbf, LockModeType.PESSIMISTIC_WRITE).get(ENCRYPT_DRIVER.getName());
            EncryptDriver driver = requireEncryptDriver(type);
            if (PasswordEncryptType.None.toString().equals(mode)) {
                convertStoredFields(driver::decrypt, null);
            } else if (PasswordEncryptType.None.toString().equals(old.value())) {
                convertStoredFields(null, verifiedEncryptor(driver::encrypt, driver::decrypt));
            }
        });

        ENCRYPT_DRIVER.installLocalBeforeUpdateExtension((old, type) -> {
            EncryptDriver next = requireEncryptDriver(type);
            String mode = lockAndReadSettings(dbf, LockModeType.PESSIMISTIC_WRITE).get(ENABLE_PASSWORD_ENCRYPT.getName());
            if (!PasswordEncryptType.None.toString().equals(mode)) {
                EncryptDriver previous = requireEncryptDriver(old.value());
                convertStoredFields(previous::decrypt, verifiedEncryptor(next::encrypt, next::decrypt));
            }
        });
        ENCRYPT_DRIVER.installUpdateExtension((old, config) -> encryptDriver = requireEncryptDriver(config.value()));

        ENCRYPT_ALGORITHM.installLocalBeforeUpdateExtension((old, key) -> {
            Map<String, String> settings = lockAndReadSettings(dbf, LockModeType.PESSIMISTIC_WRITE);
            if (DEFAULT_DRIVER_VALUE.equals(settings.get(ENCRYPT_DRIVER.getName()))
                    && !PasswordEncryptType.None.toString().equals(settings.get(ENABLE_PASSWORD_ENCRYPT.getName()))) {
                convertStoredFields(value -> rsa.decrypt(value, old.value()),
                        verifiedEncryptor(value -> rsa.encrypt(value, key), value -> rsa.decrypt(value, key)));
            }
        });
        ENCRYPT_ALGORITHM.installUpdateExtension((old, config) -> rsa.loadKey(config.value()));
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

        encryptedFields.forEach(field -> {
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
