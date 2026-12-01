package org.zstack.kvm.memory

import org.zstack.kvm.memory.APIRecoverVmMemoryMigrationHoldEvent

doc {
    title "RecoverVmMemoryMigrationHold"

    category "memoryOptimization"

    desc """解除云主机的内存迁移锁（以长任务提交，仅供运维使用）。热迁移结果无法自动核实时，迁移锁会一直保留在源物理机上，期间源物理机暂停主动回收与写回，其上云主机热迁移按普通迁移进行，自动核对会在每次观测源物理机后重试。运维先确认云主机实际所在（有多个实例时先停掉不该存在的实例），再调用本接口：confirmedHostUuid传云主机当前所在的物理机，可以是这次迁移的源或目标，也可以是之后迁移到的其他物理机；云主机已停止时不传。平台与相关物理机核实一致后，在当前物理机上恢复绑定（该物理机没有服务管理的ZRAM池时无需绑定），再释放原源物理机上的锁；初次核实不一致时长任务失败并给出原因，不执行绑定或解除；绑定后复核云主机位置不一致时，长任务失败并保留源物理机上的锁，当前物理机上的绑定可能已更新。"""

    rest {
        request {
			url "PUT /v1/vm-instances/{uuid}/actions"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIRecoverVmMemoryMigrationHoldMsg.class

            desc """解除云主机的内存迁移锁"""
            
			params {

				column {
					name "uuid"
					enclosedIn "recoverVmMemoryMigrationHold"
					desc "云主机UUID"
					location "url"
					type "String"
					optional false
					since "5.5.48"
				}
				column {
					name "confirmedHostUuid"
					enclosedIn "recoverVmMemoryMigrationHold"
					desc "运维确认的云主机当前所在物理机，可以是这次迁移的源、目标或之后迁移到的物理机；云主机已停止时不传"
					location "body"
					type "String"
					optional true
					since "5.5.48"
				}
				column {
					name "resourceUuid"
					enclosedIn "recoverVmMemoryMigrationHold"
					desc "长任务的UUID，可选"
					location "body"
					type "String"
					optional true
					since "5.5.48"
				}
				column {
					name "tagUuids"
					enclosedIn "recoverVmMemoryMigrationHold"
					desc "标签UUID列表"
					location "body"
					type "List"
					optional true
					since "5.5.48"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "body"
					type "List"
					optional true
					since "5.5.48"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "body"
					type "List"
					optional true
					since "5.5.48"
				}
			}
        }

        response {
            clz APIRecoverVmMemoryMigrationHoldEvent.class
        }
    }
}