package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.APIApplyFeaturePluginsEvent

doc {
    title "ApplyFeaturePlugins"

    category "external.plugin"

    desc """重启所有管理节点，使等待重启的功能插件生效。重启开始后即返回，重启期间API暂时不可用，云主机不受影响。没有等待重启的插件时拒绝"""

    rest {
        request {
			url "PUT /v1/feature-plugins/actions"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIApplyFeaturePluginsMsg.class

            desc """"""
            
			params {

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
            clz APIApplyFeaturePluginsEvent.class
        }
    }
}
