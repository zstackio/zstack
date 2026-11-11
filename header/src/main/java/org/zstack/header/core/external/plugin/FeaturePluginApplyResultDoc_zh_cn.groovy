package org.zstack.header.core.external.plugin

import java.lang.String
import org.zstack.header.core.external.plugin.FeaturePluginInventory

doc {

	title "重启管理节点使功能插件生效的结果"

	field {
		name "startedAt"
		desc "开始时间"
		type "String"
		since "5.5.48"
	}
	field {
		name "finishedAt"
		desc "结束时间，为空表示仍在进行"
		type "String"
		since "5.5.48"
	}
	field {
		name "nodes"
		desc "每个管理节点的结果：键为管理节点IP，值为ok或失败原因"
		type "Map"
		since "5.5.48"
	}
	field {
		name "undoneNode"
		desc "第一个启动的管理节点带上插件变更后没能启动时，该管理节点IP；变更已撤销"
		type "String"
		since "5.5.48"
	}
	field {
		name "undoneReason"
		desc "该管理节点没能启动的原因"
		type "String"
		since "5.5.48"
	}
	ref {
		name "undonePlugins"
		path "org.zstack.header.core.external.plugin.FeaturePluginApplyResult.undonePlugins"
		desc "撤销的插件变更：插件、版本及撤销的操作（pendingAction）"
		type "List"
		since "5.5.48"
		clz FeaturePluginInventory.class
	}
	field {
		name "mode"
		desc "生效方式：rolling 逐个重启管理节点、界面保持可用；full 全部停止后再启动"
		type "String"
		since "5.5.48"
	}
	field {
		name "step"
		desc "当前进行的步骤，结束后为空"
		type "String"
		since "5.5.48"
	}
	field {
		name "keptPlugins"
		desc "生效前因出现数据而取消卸载、继续保留的插件：每项含 id、version、reason"
		type "List"
		since "5.5.48"
	}
}
