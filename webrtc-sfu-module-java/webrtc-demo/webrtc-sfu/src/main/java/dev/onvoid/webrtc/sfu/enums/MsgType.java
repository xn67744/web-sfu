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

    /** 获取其他登录者Id */
    getClients,

    /** 创建PC */
    create,

    /** 让sfu创建offer */
    createOffer,

    /** 关闭PC */
    close,

    /** 分辨率 */
    definition,

    /** 保存 */
    recordStream;
}
