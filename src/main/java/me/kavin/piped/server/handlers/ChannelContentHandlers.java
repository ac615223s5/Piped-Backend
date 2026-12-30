package me.kavin.piped.server.handlers;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonWriter;
import me.kavin.piped.utils.ExceptionHandler;
import me.kavin.piped.utils.obj.ChannelTabData;
import me.kavin.piped.utils.resp.InvalidRequestResponse;
import org.apache.commons.lang3.StringUtils;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.MultiInfoItemsCollector;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.localization.TimeAgoParser;
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper;
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubePlaylistInfoItemExtractor;
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamInfoItemExtractor;
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamInfoItemLockupExtractor;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import static me.kavin.piped.consts.Constants.YOUTUBE_SERVICE;
import static me.kavin.piped.consts.Constants.mapper;
import static me.kavin.piped.utils.CollectionUtils.collectRelatedItems;

/**
 * Sorting and searching the content of a channel.
 */
public class ChannelContentHandlers {

    private static final Pattern CHANNEL_ID = Pattern.compile("UC[\\w-]{22}");
    private static final List<String> SORTABLE_TABS = List.of(ChannelTabs.VIDEOS, ChannelTabs.SHORTS, ChannelTabs.LIVESTREAMS);
    private static final String SORT_LATEST = "latest";
    private static final String SORT_POPULAR = "popular";
    private static final String SORT_OLDEST = "oldest";
    private static final List<String> SORTS = List.of(SORT_LATEST, SORT_POPULAR, SORT_OLDEST);

    // Protobuf parameter selecting the search tab of a channel
    private static final String SEARCH_TAB_PARAMS = "EgZzZWFyY2jyBgQKAloA";
    // The names of the sort options are localized, so this must match the names in SORTS
    private static final Localization LOCALIZATION = new Localization("en", "US");

    public static byte[] sortedTabResponse(String channelId, String tab, String sort, String prevPageStr)
            throws IOException, ExtractionException {

        validateChannelId(channelId);
        if (!SORTABLE_TABS.contains(tab))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("tab must be one of " + SORTABLE_TABS));
        if (!SORTS.contains(sort))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("sort must be one of " + SORTS));

        final ListLinkHandler tabHandler = YOUTUBE_SERVICE.getChannelTabLHFactory()
                .fromQuery("channel/" + channelId, List.of(tab), "");

        if (!StringUtils.isEmpty(prevPageStr)) {
            Page prevPage = mapper.readValue(prevPageStr, Page.class);
            if (prevPage == null)
                ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("nextpage is invalid"));
            return pageResponse(ChannelTabInfo.getMoreItems(YOUTUBE_SERVICE, tabHandler, prevPage));
        }

        final ChannelTabInfo info = ChannelTabInfo.getInfo(YOUTUBE_SERVICE, tabHandler);

        if (sort.equals(SORT_LATEST))
            return response(info.getRelatedItems(), info.getNextPage());

        final Page sortPage = info.getSortOptionPages() == null ? null : info.getSortOptionPages().get(sort);

        if (sortPage != null)
            return pageResponse(ChannelTabInfo.getMoreItems(YOUTUBE_SERVICE, tabHandler, sortPage));

        // YouTube offers no sort options for channels with little content. If everything fits on one page, sort it here.
        if (info.hasNextPage())
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("This channel can't be sorted by " + sort));

        return response(sortItems(info.getRelatedItems(), sort), null);
    }

    public static byte[] searchResponse(String channelId, String query, String continuation)
            throws IOException, ExtractionException {

        validateChannelId(channelId);
        if (StringUtils.isBlank(query))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("q is a required parameter"));

        final var body = YoutubeParsingHelper.prepareDesktopJsonBuilder(LOCALIZATION, ContentCountry.DEFAULT);
        if (StringUtils.isEmpty(continuation))
            body.value("browseId", channelId)
                    .value("params", SEARCH_TAB_PARAMS)
                    .value("query", query);
        else
            body.value("continuation", continuation);

        final JsonObject response = YoutubeParsingHelper.getJsonPostResponse("browse",
                JsonWriter.string(body.done()).getBytes(StandardCharsets.UTF_8), LOCALIZATION);
        YoutubeParsingHelper.defaultAlertsCheck(response);

        final MultiInfoItemsCollector collector = new MultiInfoItemsCollector(YOUTUBE_SERVICE.getServiceId());
        final String nextpage = collectSearchItems(collector, getSearchContents(response));

        return mapper.writeValueAsBytes(new ChannelTabData(nextpage, collectRelatedItems(collector.getItems())));
    }

    private static List<JsonObject> getSearchContents(JsonObject response) {
        final List<JsonObject> contents = new ArrayList<>();

        // first page
        response.getObject("contents").getObject("twoColumnBrowseResultsRenderer").getArray("tabs")
                .streamAsJsonObjects()
                .map(tab -> tab.getObject("expandableTabRenderer").getObject("content")
                        .getObject("sectionListRenderer").getArray("contents"))
                .flatMap(JsonArray::streamAsJsonObjects)
                .forEach(contents::add);

        // continuations
        response.getArray("onResponseReceivedActions")
                .streamAsJsonObjects()
                .map(action -> action.getObject("appendContinuationItemsAction").getArray("continuationItems"))
                .flatMap(JsonArray::streamAsJsonObjects)
                .forEach(contents::add);

        return contents;
    }

    /**
     * @return the continuation token of the next page, if there is any
     */
    private static String collectSearchItems(MultiInfoItemsCollector collector, List<JsonObject> contents) {
        final TimeAgoParser timeAgoParser = YOUTUBE_SERVICE.getTimeAgoParser(LOCALIZATION);
        String continuation = null;

        for (JsonObject content : contents) {
            if (content.has("continuationItemRenderer")) {
                continuation = content.getObject("continuationItemRenderer").getObject("continuationEndpoint")
                        .getObject("continuationCommand").getString("token");
                continue;
            }

            content.getObject("itemSectionRenderer").getArray("contents").streamAsJsonObjects().forEach(item -> {
                if (item.has("videoRenderer")) {
                    collector.commit(new YoutubeStreamInfoItemExtractor(item.getObject("videoRenderer"), timeAgoParser));
                } else if (item.has("playlistRenderer")) {
                    collector.commit(new YoutubePlaylistInfoItemExtractor(item.getObject("playlistRenderer")));
                } else if ("LOCKUP_CONTENT_TYPE_VIDEO".equals(item.getObject("lockupViewModel").getString("contentType"))) {
                    collector.commit(new YoutubeStreamInfoItemLockupExtractor(item.getObject("lockupViewModel"), timeAgoParser));
                }
            });
        }

        return continuation;
    }

    private static List<InfoItem> sortItems(List<InfoItem> items, String sort) {
        final List<InfoItem> sorted = new ArrayList<>(items);
        if (sort.equals(SORT_OLDEST))
            Collections.reverse(sorted);
        else
            sorted.sort(Comparator.comparingLong((InfoItem item) ->
                    item instanceof StreamInfoItem stream ? stream.getViewCount() : -1).reversed());
        return sorted;
    }

    private static void validateChannelId(String channelId) {
        if (channelId == null || !CHANNEL_ID.matcher(channelId).matches())
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("Invalid channel id"));
    }

    private static byte[] pageResponse(ListExtractor.InfoItemsPage<InfoItem> page) throws IOException {
        return response(page.getItems(), page.getNextPage());
    }

    private static byte[] response(List<InfoItem> items, Page nextPage) throws IOException {
        return mapper.writeValueAsBytes(new ChannelTabData(
                nextPage == null ? null : mapper.writeValueAsString(nextPage), collectRelatedItems(items)));
    }
}
