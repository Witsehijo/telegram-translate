import Foundation
import NaturalLanguage
import SwiftSignalKit
import TelegramCore
import AccountContext
import LocalizedPeerData
import TransGram

// Connects TransGram's translators (submodules/TransGram) to Telegram's chats.

/// Translates whole chats: Telegram hands over the messages on screen and stores what comes back with each message.
public final class TransGramTranslationService: ExperimentalInternalTranslationService {
    /// `device` is Apple's on-device translation, where the iPhone has it.
    public init(device: ExperimentalInternalTranslationService?) {
        guard let device else {
            return
        }
        TransGramTranslator.deviceTranslator = { texts, target, completion in
            let recognizer = NLLanguageRecognizer()
            recognizer.processString(texts.joined(separator: "\n"))
            guard let source = recognizer.dominantLanguage?.rawValue else {
                completion(nil)
                return
            }
            if normalizeTranslationLanguage(source) == normalizeTranslationLanguage(target) {
                completion(texts)
                return
            }
            var keyed: [AnyHashable: String] = [:]
            for (index, text) in texts.enumerated() {
                keyed[AnyHashable(index)] = text
            }
            let _ = (device.translate(texts: keyed, fromLang: source, toLang: target)
            |> deliverOnMainQueue).startStandalone(next: { result in
                let list = texts.indices.compactMap { result?[AnyHashable($0)] }
                completion(list.count == texts.count ? list : nil)
            })
        }
    }

    public func translate(texts: [AnyHashable: String], fromLang: String, toLang: String) -> Signal<[AnyHashable: String]?, NoError> {
        return Signal { subscriber in
            let isDisposed = Atomic<Bool>(value: false)
            let entries = texts.map { (key: $0.key, text: $0.value) }
            var context: [String] = []
            if let messageId = entries.first?.key.base as? EngineMessage.Id {
                context = TransGramTranslator.context(chat: messageId.peerId.toInt64())
            }

            // Ten at a time: what is done is remembered, so a retry only asks for the rest.
            func run(_ start: Int, _ done: [AnyHashable: String], _ attempt: Int) {
                if isDisposed.with({ $0 }) {
                    return
                }
                if start >= entries.count {
                    subscriber.putNext(done)
                    subscriber.putCompletion()
                    return
                }
                let chunk = Array(entries[start ..< min(entries.count, start + 10)])
                TransGramTranslator.translate(chunk.map { $0.text }, to: toLang, context: context, inBackground: true, completion: { result in
                    switch result {
                    case let .success(list):
                        var done = done
                        for (entry, translation) in zip(chunk, list) {
                            done[entry.key] = translation.text
                        }
                        run(start + chunk.count, done, 0)
                    case .failure:
                        let delays = [20.0, 60.0, 180.0]
                        if attempt < delays.count {
                            Queue.mainQueue().after(delays[attempt], {
                                run(start, done, attempt + 1)
                            })
                        } else {
                            subscriber.putNext(nil)
                            subscriber.putCompletion()
                        }
                    }
                })
            }
            run(0, [:], 0)

            return ActionDisposable {
                let _ = isDisposed.swap(true)
            }
        }
    }
}

/// Reads the last messages of the chat, so the AI translator knows what a short message is about.
func transGramPrepareContext(context: AccountContext, peerId: EnginePeer.Id?, threadId: Int64?) -> Signal<Void, NoError> {
    let limit = TransGramTranslator.contextLimit
    guard let peerId, limit > 0 else {
        return .single(Void())
    }
    let accountPeerId = context.account.peerId
    return context.account.postbox.transaction { transaction -> Void in
        var threadFilter: Int64?
        if let channel = transaction.getPeer(peerId) as? TelegramChannel, channel.isForumOrMonoForum {
            threadFilter = threadId
        }
        var lines: [String] = []
        transaction.scanTopMessages(peerId: peerId, namespace: Namespaces.Message.Cloud, limit: threadFilter == nil ? limit * 2 : 100, { message in
            if lines.count >= limit {
                return false
            }
            if let threadFilter, message.threadId != threadFilter {
                return true
            }
            let text = message.text.trimmingCharacters(in: .whitespacesAndNewlines)
            if text.isEmpty {
                return true
            }
            let name: String
            if message.author?.id == accountPeerId {
                name = "Me"
            } else {
                name = message.author.flatMap(EnginePeer.init)?.compactDisplayTitle ?? "Them"
            }
            lines.append("\(name): " + (text.count > 300 ? text.prefix(300) + "…" : text))
            return true
        })
        TransGramTranslator.setContext(chat: peerId.toInt64(), lines: lines.reversed())
    }
}

/// Translates texts the user is waiting for (a message about to be sent). The completion is called on the main queue.
public func transGramTranslate(context: AccountContext, peerId: EnginePeer.Id?, threadId: Int64?, texts: [String], toLang: String, completion: @escaping (Result<[TransGramResult], TransGramError>) -> Void) {
    let _ = (transGramPrepareContext(context: context, peerId: peerId, threadId: threadId)
    |> deliverOnMainQueue).startStandalone(next: { _ in
        TransGramTranslator.translate(texts, to: toLang, context: peerId.flatMap { TransGramTranslator.context(chat: $0.toInt64()) } ?? [], completion: completion)
    })
}

/// One text with TransGram's translators; nil when none of them answered.
public func transGramTranslateText(_ text: String, toLang: String) -> Signal<String?, NoError> {
    return Signal { subscriber in
        TransGramTranslator.translate([text], to: toLang, completion: { result in
            if case let .success(list) = result {
                subscriber.putNext(list.first?.text)
            } else {
                subscriber.putNext(nil)
            }
            subscriber.putCompletion()
        })
        return EmptyDisposable
    }
}
