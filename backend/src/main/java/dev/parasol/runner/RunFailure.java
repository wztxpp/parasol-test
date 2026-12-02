package dev.parasol.runner;

/**
 * 表示用户可见的运行失败。消息只使用经过控制的说明，不保存网络异常中的原始数据。
 */
final class RunFailure extends RuntimeException {

    /**
     * 运行器在校验或 HTTP 边界构造此异常，由运行状态发布器转换为脱敏失败。
     * @param message 可呈现给用户的固定说明，可包含计算出的 HTTP 状态码
     */
    RunFailure(String message) {
        // 不附底层异常，避免历史记录意外带入地址、正文或请求头。
        super(message);
    }
}
