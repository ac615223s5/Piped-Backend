package me.kavin.piped.utils.obj.db;

import jakarta.persistence.*;

import java.util.HashSet;
import java.util.Set;

@Entity
@Table(name = "channel_groups", uniqueConstraints = @UniqueConstraint(columnNames = {"owner", "group_name"}, name = "channel_groups_owner_group_name_key"))
public class ChannelGroup {

    public ChannelGroup() {
    }

    public ChannelGroup(String groupName, User owner) {
        this.groupName = groupName;
        this.owner = owner;
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private long id;

    @Column(name = "group_name", nullable = false)
    private String groupName;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "owner", nullable = false)
    private User owner;

    @ElementCollection
    @CollectionTable(name = "channel_groups_channels", joinColumns = @JoinColumn(name = "group_id", nullable = false))
    @Column(name = "channel", length = 30, nullable = false)
    private Set<String> channels = new HashSet<>();

    public long getId() {
        return id;
    }

    public String getGroupName() {
        return groupName;
    }

    public void setGroupName(String groupName) {
        this.groupName = groupName;
    }

    public User getOwner() {
        return owner;
    }

    public void setOwner(User owner) {
        this.owner = owner;
    }

    public Set<String> getChannels() {
        return channels;
    }
}
