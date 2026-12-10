package com.openmausbot.companion.core

enum class ChatSubmissionStatus(val messageFa: String) {
    SENDING("در حال ارسال درخواست…"),
    AWAITING("درخواست ارسال شد؛ هنوز نتیجه‌ای دریافت نشده است."),
    QUEUED("درخواست در صف ارسال است؛ هنوز اجرا نشده است."),
    FORBIDDEN("برای ارسال این درخواست دسترسی ندارید."),
    UNAVAILABLE("سرویس فعلاً آماده نیست؛ ارسال درخواست تأیید نشد."),
    BUSY("گفت‌وگو مشغول است؛ ارسال درخواست تأیید نشد."),
    UNCONFIRMED("ارسال درخواست تأیید نشد.");

    companion object {
        fun fromHttpError(code: Int?) = when (code) {
            401, 403 -> FORBIDDEN
            409 -> BUSY
            503 -> UNAVAILABLE
            else -> UNCONFIRMED
        }
    }
}

/** Only the last started submission may settle this conversation's status. */
class ChatSubmissionTracker {
    class Ticket internal constructor()
    private var active: Ticket? = null
    private var pending = false

    fun start(): Ticket = Ticket().also { active = it; pending = true }

    fun settle(ticket: Ticket, status: ChatSubmissionStatus): ChatSubmissionStatus? {
        if (ticket !== active || !pending || status == ChatSubmissionStatus.SENDING) return null
        pending = false
        return status
    }
}