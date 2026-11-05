package dev.onvoid.webrtc.sfu.enums;

public enum MsgType {

    /** 新增sdp */
    sdp,

    /** 新增candidate */
    candidate,

    candidates,

    /** 推流 */
    push,

    /** 拉流 */
    pull,

    /** 打开视频 */
    openVideo,

    /** 关闭视频 */
    closeVideo,

    /** 打开音频 */
    openAudio,

    /** 关闭音频 */
    closeAudio,

    /** 获取所有的连接端Id */
    getClientIds,

    /** 获取所有流推送的端 */
    getPushRemoteClientIds,

    /** 获取当前端在本服务上面所收到的其他端的流 */
    getReciveLocalClientIds,

    /** 创建PC */
    create,

    /** 关闭PC */
    close,

    /** 分辨率 */
    definition,

    /** 保存 */
    recordStream,

    /** 结束录制 **/
    stopRecordStream,

    /** 播放文件 */
    playVideo,

    /** 调度 */
    dispatch,

    /** Sip呼叫 */
    sipCall;
}
