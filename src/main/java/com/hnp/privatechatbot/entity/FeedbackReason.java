package com.hnp.privatechatbot.entity;

/** Why a user marked a reply as not helpful. */
public enum FeedbackReason {
    WRONG_ANSWER("پاسخ نادرست است"),
    WRONG_SOURCE("از سند یا منبع اشتباه پاسخ داد"),
    INCOMPLETE("پاسخ ناقص است"),
    OUTDATED("اطلاعات قدیمی است"),
    NOT_FOUND("پاسخ را پیدا نکرد"),
    OTHER("مورد دیگر");

    private final String titleFa;

    FeedbackReason(String titleFa) {
        this.titleFa = titleFa;
    }

    public String getTitleFa() {
        return titleFa;
    }
}
