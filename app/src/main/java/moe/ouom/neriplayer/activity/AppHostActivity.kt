package moe.ouom.neriplayer.activity

import moe.ouom.neriplayer.byd.BydDebugOverlay

/**
 * 清单里真正注册的主界面
 *
 * 应用内打开主界面都要指向这里。[MainActivity] 这个组件名留给了默认图标的桌面入口，
 * 换成别的图标后它会被停用，再用它启动会失败
 */
class AppHostActivity : MainActivity() {
    override fun onResume() {
        super.onResume()
        // 临时联调：打开界面时展示最近的小迪协议记录，定位完成后删除
        runCatching { BydDebugOverlay.show(this) }
    }
}
