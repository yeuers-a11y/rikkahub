package me.rerere.rikkahub.service

/** [ChatService] 按会话、消息 ID 操作时，目标不存在或参数不合法抛出的异常 */
sealed class ChatOperationException(override val message: String) : RuntimeException(message)

class BadRequestException(message: String) : ChatOperationException(message)

class NotFoundException(message: String) : ChatOperationException(message)
