package com.luna.music.car.adaption.platform

import moe.ouom.neriplayer.byd.BydVoiceReceiver

/**
 * 官方汽水音乐车机版（com.luna.music.car）注册的小迪媒体广播接收器组件名。
 *
 * 小迪侧可能按显式组件名投递 AUTOVOICE_COMMON_* / AUTOVOICE_MEDIA_REGISTER；
 * 这里用同名类转发到 NeriPlayer 的 BYD 语音桥，保证两种投递方式都能到达。
 */
class BYDMediaReceiverImpl : BydVoiceReceiver()
