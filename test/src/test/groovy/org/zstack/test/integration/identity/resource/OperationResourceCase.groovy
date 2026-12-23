package org.zstack.test.integration.identity.resource

import org.zstack.core.Platform
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.FeaturePluginPersistenceUnits
import org.zstack.core.errorcode.GlobalErrorCodeI18nService
import org.zstack.header.errorcode.OperationFailureException
import org.zstack.header.identity.AccountConstant
import org.zstack.header.identity.rbac.RBAC
import org.zstack.header.identity.rbac.RBACEntity
import org.zstack.header.message.APIMessage
import org.zstack.header.vm.VmInstanceState
import org.zstack.header.vm.VmInstanceVO
import org.zstack.identity.rbac.OperationTargetAPIRequestChecker
import org.zstack.sdk.AccountInventory
import org.zstack.sdk.CreateVmInstanceAction
import org.zstack.sdk.ImageInventory
import org.zstack.sdk.InstanceOfferingInventory
import org.zstack.sdk.L3NetworkInventory
import org.zstack.sdk.SessionInventory
import org.zstack.sdk.UpdateInstanceOfferingAction
import org.zstack.sdk.VmInstanceInventory
import org.zstack.test.integration.ZStackTest
import org.zstack.test.integration.identity.Env
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.utils.gson.JSONObjectUtil
/**
 * Created by camile on 2017/6/11.
 */
class OperationResourceCase extends SubCase {
    // the classes of a plugin have a loader of their own, and the platform starts without them
    static final String PLUGIN = '''
package trial

import org.springframework.http.HttpMethod
import org.zstack.header.identity.Action
import org.zstack.header.identity.OwnedByAccount
import org.zstack.header.identity.rbac.RBACDescription
import org.zstack.header.image.ImageVO
import org.zstack.header.message.*
import org.zstack.header.rest.RestRequest
import org.zstack.header.vm.VmInstanceVO
import org.zstack.header.zone.ZoneVO

class TrialThingVO implements OwnedByAccount {
    String accountUuid
}

@Action(category = "trial", names = ["read"])
@RestRequest(path = "/trial", method = HttpMethod.GET, responseClass = APIReply)
class APIReadTrialMsg extends APISyncCallMessage {
    @APIParam(resourceType = VmInstanceVO, required = false)
    String vmUuid
    @APIParam(resourceType = ImageVO, required = false)
    List<String> imageUuids
    @APIParam(resourceType = VmInstanceVO, required = false, noOwnerCheck = true)
    String anyVmUuid
    @APIParam(resourceType = ZoneVO, required = false)
    String zoneUuid
    @APIParam(resourceType = TrialThingVO, required = false)
    String thingUuid
}

@Action(category = "trial", names = ["write"])
@RestRequest(path = "/trial", method = HttpMethod.POST, responseClass = APIEvent)
class APIWriteTrialMsg extends APIMessage {
    @APIParam(resourceType = VmInstanceVO, required = false)
    String vmUuid
    @APIParam(resourceType = ImageVO, required = false)
    List<String> imageUuids
    @APIParam(resourceType = VmInstanceVO, required = false, noOwnerCheck = true)
    String anyVmUuid
    @APIParam(resourceType = ZoneVO, required = false)
    String zoneUuid
    @APIParam(resourceType = TrialThingVO, required = false)
    String thingUuid
}

class TrialRBACInfo implements RBACDescription {
    void permissions() {
        permissionBuilder().name("trial.use").normalAPIs(APIReadTrialMsg, APIWriteTrialMsg).build()
    }
    void contributeToRoles() {}
    void roles() {
        roleBuilder().name("trial.user").uuid("12345678901234567890123456789012").permissionsByName("trial.use").build()
    }
    void globalReadableResources() {}
}
'''

    EnvSpec envSpec
    AccountInventory accountInventory

    @Override
    void clean() {
        envSpec.delete()
    }

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        envSpec = Env.oneVmBasicEnv()
    }

    void testChangeOwnerWhenVMStarting() {
        DatabaseFacade dbf = bean(DatabaseFacade.class)
        VmInstanceInventory vm = envSpec.inventoryByName("vm")
        accountInventory = createAccount {
            name = "test"
            password = "password"
        }
        VmInstanceVO vmVo = dbf.findByUuid(vm.uuid, VmInstanceVO.class)
        vmVo.setState(VmInstanceState.Starting)
        vmVo = dbf.updateAndRefresh(vmVo)

        changeResourceOwner{
            accountUuid = accountInventory.uuid
            resourceUuid = vmVo.uuid
        }

        accountInventory = createAccount {
            name = "test2"
            password = "password"
        }

        vmVo.setState(VmInstanceState.Paused)
        vmVo = dbf.updateAndRefresh(vmVo)
        changeResourceOwner {
            accountUuid = accountInventory.uuid
            resourceUuid = vmVo.uuid
        }
    }

    void testShareResourceAgain(){
        logInByAccount {
            accountName = AccountConstant.INITIAL_SYSTEM_ADMIN_NAME
            password = AccountConstant.INITIAL_SYSTEM_ADMIN_PASSWORD
        }

        InstanceOfferingInventory instanceOfferingInventory = envSpec.inventoryByName("instanceOffering")
        shareResource {
            resourceUuids = [instanceOfferingInventory.uuid]
            accountUuids = [accountInventory.uuid]
        }

        revokeResourceSharing{
            resourceUuids = [instanceOfferingInventory.uuid]
            accountUuids = [accountInventory.uuid]
        }
    }

    void testSharedResourceOperator() {
        def instanceOfferingInventory = envSpec.inventoryByName("instanceOffering") as InstanceOfferingInventory
        def image = envSpec.inventoryByName("image1") as ImageInventory
        shareResource {
            resourceUuids = [instanceOfferingInventory.uuid, image.uuid]
            accountUuids = [accountInventory.uuid]
        }
        logOut {
            sessionUuid = adminSession()
        }

        def session = logInByAccount {
            accountName = "test"
            password = "password"
        } as SessionInventory
        def action = new UpdateInstanceOfferingAction()
        action.sessionId = session.uuid
        action.uuid = instanceOfferingInventory.uuid
        action.name = "updated"
        assert action.call().error != null
    }

    void testResourceAccessAndReferenceErrorCodes() {
        def admin = logInByAccount {
            accountName = AccountConstant.INITIAL_SYSTEM_ADMIN_NAME
            password = AccountConstant.INITIAL_SYSTEM_ADMIN_PASSWORD
        } as SessionInventory
        def offering = envSpec.inventoryByName("instanceOffering") as InstanceOfferingInventory
        def image = envSpec.inventoryByName("image1") as ImageInventory
        def l3 = envSpec.inventoryByName("l3") as L3NetworkInventory
        def pubL3 = envSpec.inventoryByName("pubL3") as L3NetworkInventory
        def rbacTenant = createAccount {
            name = "rbac-error-code-tenant"
            password = "password"
            sessionId = admin.uuid
        } as AccountInventory

        try {
            shareResource {
                resourceUuids = [offering.uuid, image.uuid]
                accountUuids = [rbacTenant.uuid]
                sessionId = admin.uuid
            }
            def tenantSession = logInByAccount {
                accountName = rbacTenant.name
                password = "password"
            } as SessionInventory

            def directDeny = new CreateVmInstanceAction()
            directDeny.name = "91840-direct-param-deny"
            directDeny.imageUuid = image.uuid
            directDeny.instanceOfferingUuid = offering.uuid
            directDeny.l3NetworkUuids = [l3.uuid]
            directDeny.sessionId = tenantSession.uuid
            def directRet = directDeny.call()
            assert directRet.error != null
            assert directRet.error.details.contains(l3.uuid)
            assert directRet.error.globalErrorCode == "ORG_ZSTACK_IDENTITY_RBAC_10009"

            shareResource {
                resourceUuids = [l3.uuid]
                accountUuids = [rbacTenant.uuid]
                sessionId = admin.uuid
            }

            def nestedDeny = new CreateVmInstanceAction()
            nestedDeny.name = "91840-nested-ref-deny"
            nestedDeny.imageUuid = image.uuid
            nestedDeny.instanceOfferingUuid = offering.uuid
            nestedDeny.l3NetworkUuids = [l3.uuid]
            nestedDeny.vmNicParams = JSONObjectUtil.toJsonString([[l3NetworkUuid: pubL3.uuid, isDefaultNic: true]])
            nestedDeny.sessionId = tenantSession.uuid
            def nestedRet = nestedDeny.call()
            assert nestedRet.error != null
            assert nestedRet.error.details.contains(pubL3.uuid)
            assert nestedRet.error.globalErrorCode == "ORG_ZSTACK_IDENTITY_RBAC_10014"
        } finally {
            deleteAccount {
                uuid = rbacTenant.uuid
                sessionId = admin.uuid
            }
        }
    }

    void testPluginApiNamesResourcesOfThePlatform() {
        def admin = logInByAccount {
            accountName = AccountConstant.INITIAL_SYSTEM_ADMIN_NAME
            password = AccountConstant.INITIAL_SYSTEM_ADMIN_PASSWORD
        } as SessionInventory
        def vm = envSpec.inventoryByName("vm") as VmInstanceInventory
        def image = envSpec.inventoryByName("image1") as ImageInventory
        def tenant = createAccount {
            name = "plugin-api-tenant"
            password = "password"
            sessionId = admin.uuid
        } as AccountInventory
        def share = { String uuid ->
            shareResource {
                resourceUuids = [uuid]
                accountUuids = [tenant.uuid]
                sessionId = admin.uuid
            }
        }

        def loader = new GroovyClassLoader(getClass().classLoader)
        def rbacInfo = loader.parseClass(PLUGIN)
        def classes = loader.loadedClasses as List
        APIMessage.addPluginApiClasses(classes)
        def rbac = RBAC.addContractDescriptions("trial", classes, rbacInfo.classLoader)
        def apis = classes.findAll { APIMessage.isAssignableFrom(it) }
        def i18n = bean(GlobalErrorCodeI18nService.class)
        // the code of the refusal by each of the two APIs, null for a call that goes through
        def refusals = { String accountUuid, Map params ->
            apis.collect {
                def msg = it.newInstance(params) as APIMessage
                msg.session = new org.zstack.header.identity.SessionInventory(accountUuid: accountUuid)
                try {
                    new OperationTargetAPIRequestChecker().check(new RBACEntity(msg))
                    return null
                } catch (OperationFailureException e) {
                    assert params.values().flatten().any { e.errorCode.details.contains(it) }
                    ["en_US", "zh_CN"].each {
                        def said = e.errorCode.copy()
                        i18n.localizeErrorCode(said, it)
                        assert !said.message.contains("%s")
                    }
                    return e.errorCode.globalErrorCode
                }
            }
        }
        def refused = ["ORG_ZSTACK_IDENTITY_RBAC_10009"] * 2
        def allowed = [null, null]

        try {
            FeaturePluginPersistenceUnits.byClass = [(classes.find { it.simpleName == "TrialThingVO" }): null]
            // the VM belongs to accountInventory since the first test
            assert apis.size() == 2
            assert refusals(tenant.uuid, [vmUuid: vm.uuid]) == refused
            assert refusals(tenant.uuid, [imageUuids: [image.uuid]]) == refused
            assert refusals(accountInventory.uuid, [vmUuid: vm.uuid]) == allowed
            assert refusals(AccountConstant.INITIAL_SYSTEM_ADMIN_UUID, [vmUuid: vm.uuid]) == allowed
            // left out by the plugin, and of a type without an owner
            assert refusals(tenant.uuid, [anyVmUuid: vm.uuid, zoneUuid: vm.zoneUuid]) == allowed

            share(image.uuid)
            assert refusals(tenant.uuid, [imageUuids: [image.uuid]]) == allowed
            share(vm.uuid)
            assert refusals(tenant.uuid, [vmUuid: vm.uuid]) == allowed

            // an object of the plugin itself, of another account, then of a type that is not loaded
            def foreign = ["ORG_ZSTACK_IDENTITY_RBAC_10007"] * 2
            assert refusals(tenant.uuid, [thingUuid: Platform.uuid]) == foreign
            FeaturePluginPersistenceUnits.byClass = [:]
            assert refusals(tenant.uuid, [thingUuid: Platform.uuid]) == foreign
        } finally {
            FeaturePluginPersistenceUnits.byClass = [:]
            RBAC.remove(rbac)
            APIMessage.removePluginApiClasses(classes)
            deleteAccount {
                uuid = tenant.uuid
                sessionId = admin.uuid
            }
        }
    }

    @Override
    void test() {
        envSpec.create {
            testChangeOwnerWhenVMStarting()
            testShareResourceAgain()
            testSharedResourceOperator()
            testResourceAccessAndReferenceErrorCodes()
            testPluginApiNamesResourcesOfThePlatform()
        }
    }
}
