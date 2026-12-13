package com.ainscel.ainsmail.model

/** 近期邮件在列表和正文上的日期怎么写。今天两种模式都只显示时分，更早统一显示月日。 */
enum class WeekDateStyle {
    /** 昨天起始终显示月日。 */
    Date,

    /** 昨天显示「昨天」，前天显示「前天」，更早显示月日。 */
    Relative,
}
