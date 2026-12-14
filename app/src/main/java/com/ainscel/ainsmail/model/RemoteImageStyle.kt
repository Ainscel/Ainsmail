package com.ainscel.ainsmail.model

/** 邮件外链图片的加载方式。默认不自动加载，避免未经允许发出外部图片请求。 */
enum class RemoteImageStyle {
    /** 不自动加载外链图片；阅读单封邮件时仍可手动点击加载。 */
    Block,

    /** 自动加载安全清洗后的 https 外链图片。 */
    AutoLoad,
}
