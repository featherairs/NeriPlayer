package com.luna.player.impl.playerservice

import moe.ouom.neriplayer.core.player.service.car.CarMediaBrowserService

/**
 * 官方汽水音乐车机版（com.luna.music.car）的媒体浏览服务组件名。
 * 继承 NeriPlayer 自己的 CarMediaBrowserService，供按组件名绑定标准 MediaBrowserService 的车机组件兼容。
 */
class MediaBrowserPlayerService : CarMediaBrowserService()
