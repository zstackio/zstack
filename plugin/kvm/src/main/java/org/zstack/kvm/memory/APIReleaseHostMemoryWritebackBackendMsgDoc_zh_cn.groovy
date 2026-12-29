package org.zstack.kvm.memory

import org.zstack.kvm.memory.APIReleaseHostMemoryWritebackBackendEvent

doc {
    title "ReleaseHostMemoryWritebackBackend"

    category "memoryOptimization"

    desc """释放物理机的磁盘转存设备（以长任务提交），不准备新的盘：物理机重置已排空的ZRAM设备并不再使用该盘，管理节点清除该物理机记录的磁盘转存设备，之后该盘可再作为交换盘或磁盘转存设备使用。需先排空该物理机的内存压缩池；回收方式为内存压缩时，还需先关闭内存压缩和磁盘转存，回收方式为磁盘交换时不检查这两个开关。不满足时长任务以MEMORY_BACKEND_PREPARATION_INVALID失败并给出原因（如ZRAM_ENABLED、WRITEBACK_ENABLED、MEMORY_SERVICE_NOT_DRAINED）。同一物理机已有盘的准备或释放进行中时，本请求以MEMORY_HOST_BUSY拒绝。"""

    rest {
        request {
			url "PUT /v1/hosts/{uuid}/actions"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIReleaseHostMemoryWritebackBackendMsg.class

            desc """释放物理机的磁盘转存设备"""
            
			params {

				column {
					name "uuid"
					enclosedIn "releaseHostMemoryWritebackBackend"
					desc "物理机UUID"
					location "url"
					type "String"
					optional false
					since "5.7.10"
				}
				column {
					name "resourceUuid"
					enclosedIn "releaseHostMemoryWritebackBackend"
					desc "长任务的UUID，可选"
					location "body"
					type "String"
					optional true
					since "5.7.10"
				}
				column {
					name "tagUuids"
					enclosedIn "releaseHostMemoryWritebackBackend"
					desc "标签UUID列表"
					location "body"
					type "List"
					optional true
					since "5.7.10"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "body"
					type "List"
					optional true
					since "5.7.10"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "body"
					type "List"
					optional true
					since "5.7.10"
				}
			}
        }

        response {
            clz APIReleaseHostMemoryWritebackBackendEvent.class
        }
    }
}