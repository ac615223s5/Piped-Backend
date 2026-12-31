package me.kavin.piped.server.handlers;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonWriter;
import me.kavin.piped.utils.ExceptionHandler;
import me.kavin.piped.utils.resp.InvalidRequestResponse;
import org.apache.commons.lang3.StringUtils;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static me.kavin.piped.consts.Constants.mapper;
import static me.kavin.piped.utils.URLUtils.rewriteURL;

/**
 * The chat of running livestreams, and the chat replay of past ones.
 */
public class LiveChatHandlers {

    private static final Pattern VIDEO_ID = Pattern.compile("[\\w-]{11}");
    private static final Localization LOCALIZATION = new Localization("en", "US");

    /**
     * @param continuation token of a previous response, or null to start
     * @param replay       whether the token belongs to a chat replay, only used together with a token
     * @param offset       position in the video in milliseconds, only used for replays
     * @param all          whether to start with all messages instead of the ones YouTube considers relevant
     */
    public static byte[] liveChatResponse(String videoId, String continuation, boolean replay, String offset, boolean all)
            throws IOException, ExtractionException {

        if (videoId == null || !VIDEO_ID.matcher(videoId).matches())
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("Invalid video id"));
        if (!StringUtils.isEmpty(offset) && (!StringUtils.isNumeric(offset) || offset.length() > 12))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("offset must be a number of milliseconds"));

        final boolean start = StringUtils.isEmpty(continuation);

        if (start) {
            final JsonObject chat = fetch("next", "videoId", videoId, null).getObject("contents")
                    .getObject("twoColumnWatchNextResults").getObject("conversationBar").getObject("liveChatRenderer");
            continuation = chat.getArray("continuations").getObject(0)
                    .getObject("reloadContinuationData").getString("continuation");
            replay = chat.getBoolean("isReplay", false);
        }

        JsonObject chat = continuation == null ? new JsonObject() : fetchChat(continuation, replay, offset);

        if (start && all) {
            // the second entry of the menu is the unfiltered chat
            final String allContinuation = chat.getObject("header").getObject("liveChatHeaderRenderer")
                    .getObject("viewSelector").getObject("sortFilterSubMenuRenderer").getArray("subMenuItems")
                    .getObject(1).getObject("continuation").getObject("reloadContinuationData").getString("continuation");
            if (allContinuation != null)
                chat = fetchChat(allContinuation, replay, offset);
        }

        return mapper.writeValueAsBytes(toResponse(chat, replay));
    }

    private static JsonObject fetchChat(String continuation, boolean replay, String offset)
            throws IOException, ExtractionException {
        return fetch(replay ? "live_chat/get_live_chat_replay" : "live_chat/get_live_chat",
                "continuation", continuation, replay ? StringUtils.defaultIfEmpty(offset, "0") : null)
                .getObject("continuationContents").getObject("liveChatContinuation");
    }

    private static JsonObject fetch(String endpoint, String key, String value, String offset)
            throws IOException, ExtractionException {
        final var body = YoutubeParsingHelper.prepareDesktopJsonBuilder(LOCALIZATION, ContentCountry.DEFAULT)
                .value(key, value);
        if (offset != null)
            body.object("currentPlayerState").value("playerOffsetMs", offset).end();

        return YoutubeParsingHelper.getJsonPostResponse(endpoint,
                JsonWriter.string(body.done()).getBytes(StandardCharsets.UTF_8), LOCALIZATION);
    }

    private static ObjectNode toResponse(JsonObject chat, boolean replay) {
        final ObjectNode response = mapper.createObjectNode();
        response.put("replay", replay);

        // missing once the chat has ended
        String continuation = null, seekContinuation = null;
        for (Object entry : chat.getArray("continuations")) {
            final JsonObject object = (JsonObject) entry;
            for (String type : object.keySet()) {
                final String token = object.getObject(type).getString("continuation");
                if (type.equals("playerSeekContinuationData"))
                    seekContinuation = token;
                else if (continuation == null)
                    continuation = token;
            }
        }
        response.put("continuation", continuation);
        if (replay)
            response.put("seekContinuation", seekContinuation);

        final ArrayNode messages = response.putArray("messages");
        final ArrayNode removedIds = response.putArray("removedIds");
        final ArrayNode removedAuthors = response.putArray("removedAuthors");

        for (Object entry : chat.getArray("actions")) {
            final JsonObject action = (JsonObject) entry;
            if (action.has("replayChatItemAction")) {
                final JsonObject replayAction = action.getObject("replayChatItemAction");
                final long offset = parseLong(replayAction.getString("videoOffsetTimeMsec"));
                for (Object inner : replayAction.getArray("actions"))
                    collect((JsonObject) inner, offset, messages, removedIds, removedAuthors);
            } else {
                collect(action, null, messages, removedIds, removedAuthors);
            }
        }

        return response;
    }

    private static void collect(JsonObject action, Long offset, ArrayNode messages, ArrayNode removedIds, ArrayNode removedAuthors) {
        if (action.has("addChatItemAction")) {
            addMessage(action.getObject("addChatItemAction").getObject("item"), offset, messages);
        } else if (action.has("replaceChatItemAction")) {
            final JsonObject replace = action.getObject("replaceChatItemAction");
            removedIds.add(replace.getString("targetItemId"));
            addMessage(replace.getObject("replacementItem"), offset, messages);
        } else if (action.has("removeChatItemAction")) {
            removedIds.add(action.getObject("removeChatItemAction").getString("targetItemId"));
        } else if (action.has("removeChatItemByAuthorAction")) {
            removedAuthors.add(action.getObject("removeChatItemByAuthorAction").getString("externalChannelId"));
        }
    }

    private static void addMessage(JsonObject item, Long offset, ArrayNode messages) {
        for (String rendererName : item.keySet()) {
            final String type = switch (rendererName) {
                case "liveChatTextMessageRenderer" -> "text";
                case "liveChatPaidMessageRenderer" -> "paid";
                case "liveChatPaidStickerRenderer" -> "sticker";
                case "liveChatMembershipItemRenderer" -> "membership";
                case "liveChatSponsorshipsGiftPurchaseAnnouncementRenderer",
                     "liveChatSponsorshipsGiftRedemptionAnnouncementRenderer" -> "gift";
                default -> null;
            };
            if (type == null) continue;

            final JsonObject renderer = item.getObject(rendererName);
            // gift purchases have the author and the text nested in a header
            final JsonObject giftHeader = renderer.getObject("header").getObject("liveChatSponsorshipsHeaderRenderer");
            final JsonObject author = giftHeader.has("authorName") ? giftHeader : renderer;

            final ObjectNode message = messages.addObject();
            message.put("id", renderer.getString("id"));
            message.put("type", type);
            if (offset != null)
                message.put("offset", offset);
            message.put("timestamp", parseLong(renderer.getString("timestampUsec")) / 1000);
            message.put("author", getText(author.getObject("authorName")));
            message.put("authorId", renderer.getString("authorExternalChannelId"));
            message.put("authorAvatar", getImage(author.getObject("authorPhoto")));
            addBadges(author.getArray("authorBadges"), message);

            final ArrayNode content = message.putArray("content");
            addContent(renderer.getObject("message"), content);

            switch (type) {
                case "paid" -> {
                    message.put("amount", getText(renderer.getObject("purchaseAmountText")));
                    message.put("color", getColor(renderer, "bodyBackgroundColor"));
                    message.put("textColor", getColor(renderer, "bodyTextColor"));
                }
                case "sticker" -> {
                    message.put("amount", getText(renderer.getObject("purchaseAmountText")));
                    message.put("color", getColor(renderer, "backgroundColor"));
                    message.put("textColor", getColor(renderer, "moneyChipTextColor"));
                    message.put("sticker", getImage(renderer.getObject("sticker")));
                }
                case "membership" -> message.put("header", StringUtils.firstNonBlank(
                        getText(renderer.getObject("headerPrimaryText")), getText(renderer.getObject("headerSubtext"))));
                case "gift" -> message.put("header", getText(giftHeader.getObject("primaryText")));
            }
        }
    }

    private static void addBadges(JsonArray badges, ObjectNode message) {
        for (Object entry : badges) {
            final JsonObject badge = ((JsonObject) entry).getObject("liveChatAuthorBadgeRenderer");
            // only the badges of members have a custom image
            if (badge.has("customThumbnail")) {
                message.put("member", true);
                message.put("memberBadge", getImage(badge.getObject("customThumbnail")));
                continue;
            }
            switch (badge.getObject("icon").getString("iconType", "")) {
                case "OWNER" -> message.put("owner", true);
                case "MODERATOR" -> message.put("moderator", true);
                case "VERIFIED" -> message.put("verified", true);
            }
        }
    }

    private static void addContent(JsonObject text, ArrayNode content) {
        if (text.has("simpleText"))
            content.addObject().put("text", text.getString("simpleText"));

        for (Object entry : text.getArray("runs")) {
            final JsonObject run = (JsonObject) entry;
            final ObjectNode part = content.addObject();

            if (run.has("emoji")) {
                final JsonObject emoji = run.getObject("emoji");
                if (emoji.getBoolean("isCustomEmoji", false)) {
                    part.put("text", emoji.getArray("shortcuts").getString(0, ""));
                    part.put("image", getImage(emoji.getObject("image")));
                } else {
                    part.put("text", emoji.getString("emojiId"));
                }
                continue;
            }

            part.put("text", run.getString("text"));
            if (run.has("navigationEndpoint")) {
                try {
                    part.put("url", YoutubeParsingHelper.getUrlFromNavigationEndpoint(run.getObject("navigationEndpoint")));
                } catch (RuntimeException ignored) {
                    // still shown as text
                }
            }
        }
    }

    private static String getText(JsonObject text) {
        return YoutubeParsingHelper.getTextFromObject(text);
    }

    private static String getImage(JsonObject image) {
        final JsonArray thumbnails = image.getArray("thumbnails");
        if (thumbnails.isEmpty())
            return null;
        final String url = thumbnails.getObject(thumbnails.size() - 1).getString("url");
        return rewriteURL(StringUtils.startsWith(url, "//") ? "https:" + url : url);
    }

    /**
     * YouTube uses ARGB integers, the alpha channel is always opaque for the ones used here.
     */
    private static String getColor(JsonObject renderer, String key) {
        return renderer.has(key) ? String.format("#%06x", renderer.getLong(key) & 0xFFFFFF) : null;
    }

    private static long parseLong(String value) {
        return StringUtils.isNumeric(value) ? Long.parseLong(value) : 0;
    }
}
