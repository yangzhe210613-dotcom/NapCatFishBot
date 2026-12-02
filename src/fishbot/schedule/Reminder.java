package fishbot.schedule;

/** 一条待触发的提醒。userId 为被提醒人；creatorId 为设置人。 */
public record Reminder(
        String id,
        long groupId,
        long userId,
        String userName,
        long creatorId,
        String creatorName,
        String content,
        long fireAt,
        long createdAt,
        String delayLabel) {
}
