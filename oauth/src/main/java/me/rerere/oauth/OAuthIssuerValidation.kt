package me.rerere.oauth

/**
 * RFC 9207 授权响应 issuer 校验，防御授权服务器混淆（mix-up）攻击。
 *
 * - 响应带 `iss` 时必须与发起授权前记录的 issuer 完全一致（简单字符串比较）；
 * - 授权服务器在元数据中声明 `authorization_response_iss_parameter_supported` 时，缺少 `iss` 也视为无效。
 *
 * @return 校验失败的原因；通过时返回 null。
 */
fun validateAuthorizationResponseIssuer(
    expectedIssuer: String,
    receivedIssuer: String?,
    issParameterSupported: Boolean,
): String? = when {
    receivedIssuer == null && issParameterSupported ->
        "授权响应缺少 iss 参数，但授权服务器声明会返回该参数"

    receivedIssuer != null && receivedIssuer != expectedIssuer ->
        "授权响应的 iss ($receivedIssuer) 与授权服务器 issuer ($expectedIssuer) 不一致，已中止授权"

    else -> null
}
