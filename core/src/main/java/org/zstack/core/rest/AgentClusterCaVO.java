package org.zstack.core.rest;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;

/** Internal singleton used by pre-start certificate preparation; not exposed through inventory or APIs. */
@Entity
@Table
public class AgentClusterCaVO {
    @Id
    @Column
    private int id;

    @Column(nullable = false, columnDefinition = "text")
    private String caKey;

    @Column(nullable = false, columnDefinition = "text")
    private String caCert;
}
