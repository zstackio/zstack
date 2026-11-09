package org.zstack.core.db;

import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.commons.io.IOUtils;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.orm.jpa.persistenceunit.MutablePersistenceUnitInfo;
import org.springframework.orm.jpa.persistenceunit.PersistenceUnitPostProcessor;
import org.zstack.core.plugin.FeaturePlugins;
import org.zstack.header.exception.CloudRuntimeException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class JpaUnitPostProcessor implements PersistenceUnitPostProcessor {
    private String dbUser;
    private String dbPassword;
    private String dbHost;
    private String dbName;
    private BasicDataSource dataSource = null;
    
    @Override
    public void postProcessPersistenceUnitInfo(MutablePersistenceUnitInfo unit) {
        // conf/persistence.xml lists the platform's entities, the feature plugins laid into the war bring their own
        FeaturePlugins.bootRecords().values().forEach(boot -> boot.getEntities().forEach(unit::addManagedClassName));
        // a platform module lists the entities it adds beside its migrations, a module package replaces the list
        moduleEntities().forEach(unit::addManagedClassName);
        /*
        unit.addProperty("hibernate.connection.username", getDbUser());
        unit.addProperty("hibernate.connection.password", getDbPassword());
        String jdbcUrl = String.format("jdbc:mysql://%s/%s", getDbHost(), getDbName());
        unit.addProperty("hibernate.connection.url", jdbcUrl);
        unit.addProperty("hibernate.connection.driver_class", "com.mysql.jdbc.Driver");
        unit.addProperty("hibernate.dialect", "org.hibernate.dialect.MySQLInnoDBDialect");
        unit.addProperty("org.jboss.logging.provider", "log4j2");
        */
    }

    void init() {
    	dataSource = new BasicDataSource();
		dataSource.setDriverClassName("com.mysql.jdbc.Driver");
		String jdbcUrl = String.format("jdbc:mysql://%s/%s", getDbHost(), getDbName());
		dataSource.setUrl(jdbcUrl);
		dataSource.setUsername(getDbUser());
		dataSource.setPassword(getDbPassword());
    }
    
    public String getDbUser() {
        return dbUser;
    }

    public void setDbUser(String dbUser) {
        this.dbUser = dbUser;
    }

    public String getDbPassword() {
        return dbPassword;
    }

    public void setDbPassword(String dbPassword) {
        this.dbPassword = dbPassword;
    }

    public String getDbHost() {
        return dbHost;
    }

    public void setDbHost(String dbHost) {
        this.dbHost = dbHost;
    }

    public String getDbName() {
        return dbName;
    }

    public void setDbName(String dbName) {
        this.dbName = dbName;
    }
    
    public BasicDataSource getDataSource() {
    	return dataSource;
    }

    static List<String> moduleEntities() {
        List<String> ret = new ArrayList<>();
        try {
            for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:db/modules/*/entities")) {
                try (InputStream in = r.getInputStream()) {
                    for (String line : IOUtils.readLines(in, StandardCharsets.UTF_8)) {
                        if (!line.trim().isEmpty()) {
                            ret.add(line.trim());
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new CloudRuntimeException("cannot read the entities of the platform modules", e);
        }
        return ret;
    }
}
