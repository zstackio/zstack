package org.zstack.kvm.memory

import org.zstack.kvm.memory.APIResumeMemoryOptimizationEvent

doc {
    title "ResumeMemoryOptimization"

    category "memoryOptimization"

    desc """恢复集群内物理机的内存优化，已排空的物理机重建ZRAM池（以长任务提交）。后端在同一长任务中按集群顺序逐台下发并等待每台完成；不同任务对同一台物理机的操作顺序不保证；长任务结果采用平台批量操作结果格式，每台物理机一项，失败项的error给出错误码与原因，例如：{"results":[{"uuid":"物理机A的UUID","success":true},{"uuid":"物理机B的UUID","success":false,"error":{"code":"...","details":"..."}}]}。"""

    rest {
        request {
			url "PUT /v1/clusters/{uuid}/actions"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIResumeMemoryOptimizationMsg.class

            desc """恢复集群内物理机的内存优化，已排空的物理机重建ZRAM池（以长任务提交）"""
            
			params {

				column {
					name "uuid"
					enclosedIn "resumeMemoryOptimization"
					desc "集群UUID"
					location "url"
					type "String"
					optional false
					since "5.5.48"
				}
				column {
					name "hostUuid"
					enclosedIn "resumeMemoryOptimization"
					desc "只处理集群内的这一台物理机；不填则逐台处理集群内全部KVM物理机"
					location "body"
					type "String"
					optional true
					since "5.5.48"
				}
				column {
					name "resourceUuid"
					enclosedIn "resumeMemoryOptimization"
					desc "长任务的UUID，可选"
					location "body"
					type "String"
					optional true
					since "5.5.48"
				}
				column {
					name "tagUuids"
					enclosedIn "resumeMemoryOptimization"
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
            clz APIResumeMemoryOptimizationEvent.class
        }
    }
}