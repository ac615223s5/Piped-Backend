package me.kavin.piped.server.handlers.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.kavin.piped.utils.DatabaseHelper;
import me.kavin.piped.utils.DatabaseSessionFactory;
import me.kavin.piped.utils.ExceptionHandler;
import me.kavin.piped.utils.obj.db.ChannelGroup;
import me.kavin.piped.utils.obj.db.User;
import me.kavin.piped.utils.resp.AcceptedResponse;
import me.kavin.piped.utils.resp.AuthenticationFailureResponse;
import me.kavin.piped.utils.resp.InvalidRequestResponse;
import org.apache.commons.lang3.StringUtils;
import org.hibernate.Session;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static me.kavin.piped.consts.Constants.mapper;

public class ChannelGroupHandlers {

    private static final int MAX_NAME_LENGTH = 255;
    private static final Pattern CHANNEL_ID = Pattern.compile("UC[A-Za-z0-9_-]{22}");

    public static byte[] channelGroupsResponse(String session) throws IOException {

        User user = requireUser(session);

        try (Session s = DatabaseSessionFactory.createSession()) {
            var response = mapper.createArrayNode();
            for (ChannelGroup group : DatabaseHelper.getChannelGroups(s, user))
                response.add(toJson(group));

            return mapper.writeValueAsBytes(response);
        }
    }

    /**
     * Creates the group, or replaces its channels if a group with that name already exists.
     */
    public static byte[] updateChannelGroupResponse(String session, String groupName, JsonNode channels) throws IOException {

        User user = requireUser(session);

        if (StringUtils.isBlank(groupName) || groupName.length() > MAX_NAME_LENGTH)
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("groupName must have between 1 and " + MAX_NAME_LENGTH + " characters"));

        if (channels == null || !channels.isArray())
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("channels must be an array of channel ids"));

        Set<String> channelIds = new HashSet<>();
        for (JsonNode channel : channels) {
            if (!channel.isTextual() || !CHANNEL_ID.matcher(channel.textValue()).matches())
                ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("channels contains an invalid channel id"));
            channelIds.add(channel.textValue());
        }

        try (Session s = DatabaseSessionFactory.createSession()) {
            var tr = s.beginTransaction();

            ChannelGroup group = DatabaseHelper.getChannelGroup(s, user, groupName);
            if (group == null) {
                group = new ChannelGroup(groupName, user);
                s.persist(group);
            }

            group.getChannels().retainAll(channelIds);
            group.getChannels().addAll(channelIds);

            tr.commit();

            return mapper.writeValueAsBytes(toJson(group));
        }
    }

    public static byte[] deleteChannelGroupResponse(String session, String groupName) throws IOException {

        User user = requireUser(session);

        if (StringUtils.isBlank(groupName))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("groupName is a required parameter"));

        try (Session s = DatabaseSessionFactory.createSession()) {
            var tr = s.beginTransaction();

            ChannelGroup group = DatabaseHelper.getChannelGroup(s, user, groupName);
            if (group != null)
                s.remove(group);

            tr.commit();

            return mapper.writeValueAsBytes(new AcceptedResponse());
        }
    }

    private static User requireUser(String session) {
        if (StringUtils.isBlank(session))
            ExceptionHandler.throwErrorResponse(new InvalidRequestResponse("session is a required parameter"));

        User user = DatabaseHelper.getUserFromSession(session);

        if (user == null)
            ExceptionHandler.throwErrorResponse(new AuthenticationFailureResponse());

        return user;
    }

    private static ObjectNode toJson(ChannelGroup group) {
        ObjectNode node = mapper.createObjectNode();
        node.put("groupName", group.getGroupName());
        var channels = node.putArray("channels");
        group.getChannels().stream().sorted().forEach(channels::add);
        return node;
    }
}
