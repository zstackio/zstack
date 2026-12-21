package org.zstack.kvm.memory

import org.zstack.kvm.memory.APIGetMemorySwapDisksReply

doc {
    title "GetMemorySwapDisks"

    category "memoryOptimization"

    desc """批量查询一个集群或多台物理机的交换盘及可作为交换盘的本地NVMe盘或分区，每台物理机的内容与GetHostMemorySwapDisks相同。"""

    rest {
        request {
			url "GET /v1/memory-swap-disks"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIGetMemorySwapDisksMsg.class

            desc """clusterUuid与hostUuids须且只能指定一个，均未指定、同时指定或hostUuids为空列表时拒绝。各物理机并行查询；响应在API超时前发出，届时仍未返回或尚未查询的物理机记入hostErrors。某台物理机查询失败只记入hostErrors，不使整个调用失败。容量单位为字节。只读，准备时物理机会再次检查。"""
            
			params {

				column {
					name "hostUuids"
					enclosedIn ""
					desc "KVM物理机UUID列表，至少一个；重复UUID去重；不存在或非KVM物理机拒绝。"
					location "query"
					type "List"
					optional true
					since "5.7.10"
				}
				column {
					name "clusterUuid"
					enclosedIn ""
					desc "KVM集群UUID，查询集群内全部KVM物理机。"
					location "query"
					type "String"
					optional true
					since "5.7.10"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "query"
					type "List"
					optional true
					since "5.7.10"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "query"
					type "List"
					optional true
					since "5.7.10"
				}
			}
        }

        response {
            clz APIGetMemorySwapDisksReply.class
        }
    }
}