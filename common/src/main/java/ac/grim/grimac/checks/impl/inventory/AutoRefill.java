package ac.grim.grimac.checks.impl.inventory;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.storage.verbose.Verbose;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.checks.type.PrePredictionPacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClientStatus;
import org.jetbrains.annotations.NotNull;

// Refill and inventory cheats click in the inventory where a 1.8 client never does.
// The client runs its inventory clicks at the start of a tick, before the movement packet that ends it, and answers
// transactions only between ticks. A click after the movement packet and before a transaction came from outside the
// tick: from a render or tick end handler of a mod (Mouse Tweaks) or a cheat module.
// The client also tells the server every time it opens its inventory, so a click there while it is closed comes from a
// refill that never opened it.
// A click outside the tick is only known once the transaction arrives, after it went through, so the clicks that
// follow the flags are cancelled instead. A refill flags on every click, so a lone flag doesn't cancel anything.
@CheckData(name = "AutoRefill", stableKey = "grim.inventory.auto_refill", description = "Clicked in the inventory outside the client tick or while it was closed")
public class AutoRefill extends Check implements PacketReceiveListener, PrePredictionPacketReceiveListener {
    // Shape index == kind constant value
    private static final Verbose V = Verbose
            .of("outside tick, window={sint}, slot={sint}")
            .or("inventory closed, slot={sint}");
    private static final int KIND_OUTSIDE_TICK = 0;
    private static final int KIND_INVENTORY_CLOSED = 1;
    private static final int PLAYER_INVENTORY_WINDOW = 0;

    private int flagsToCancel;
    private long flagWindowMillis;
    private long cancelClicksMillis;
    private long flagWindowStart;
    private int flagsInWindow;
    private long cancelClicksUntil;
    private boolean inventoryOpen;
    private boolean sentFlying;
    // The first click after the movement packet, flagged when a transaction arrives before the next movement packet
    private boolean clickedAfterFlying;
    private int windowClickedAfterFlying;
    private int slotClickedAfterFlying;

    public AutoRefill(GrimPlayer player) {
        super(player);
    }

    @Override
    public boolean isApplicable() {
        // The click order and the inventory open packet were read from the 1.8.9 client
        return player.getClientVersion() == ClientVersion.V_1_8;
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        super.onReload(config);
        this.flagsToCancel = config.getIntElse("AutoRefill.flags-to-cancel", 3);
        this.flagWindowMillis = config.getIntElse("AutoRefill.flag-window-seconds", 2) * 1000L;
        this.cancelClicksMillis = config.getIntElse("AutoRefill.cancel-seconds", 5) * 1000L;
    }

    private void countFlagForCancel() {
        final long now = System.currentTimeMillis();
        if (now - flagWindowStart > flagWindowMillis) {
            flagWindowStart = now;
            flagsInWindow = 0;
        }

        if (++flagsInWindow >= flagsToCancel) {
            cancelClicksUntil = now + cancelClicksMillis;
        }
    }

    // The loading screen of a new dimension replaces the inventory screen without the client closing it.
    // A respawn in the same dimension, which plugins send to refresh the player's skin, leaves the inventory screen open.
    public void onWorldChange() {
        inventoryOpen = false;
    }

    // A movement packet that the timer checks cancel never reaches the packet checks, but it still ended a client tick
    @Override
    public void onPrePredictionPacketReceive(final PacketReceiveEvent event) {
        if (isTickPacket(event.getPacketType())) {
            sentFlying = true;
            clickedAfterFlying = false;
        }
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        final PacketTypeCommon packetType = event.getPacketType();
        if (isTransaction(packetType) && player.packetStateData.lastTransactionPacketWasValid) {
            if (sentFlying && clickedAfterFlying
                    && flag(V.write(verbose(), KIND_OUTSIDE_TICK).sint(windowClickedAfterFlying).sint(slotClickedAfterFlying))) {
                countFlagForCancel();
            }
            sentFlying = false;
            clickedAfterFlying = false;
            return;
        }

        if (packetType == PacketType.Play.Client.CLIENT_STATUS) {
            final WrapperPlayClientClientStatus.Action action = new WrapperPlayClientClientStatus(event).getAction();
            if (action == WrapperPlayClientClientStatus.Action.OPEN_INVENTORY_ACHIEVEMENT) {
                inventoryOpen = true;
            } else if (action == WrapperPlayClientClientStatus.Action.PERFORM_RESPAWN) {
                // Only the death and credits screens ask to respawn, and they replaced the inventory screen
                inventoryOpen = false;
            }
            return;
        }

        if (packetType == PacketType.Play.Client.CLOSE_WINDOW) {
            inventoryOpen = false;
            return;
        }

        if (packetType != PacketType.Play.Client.CLICK_WINDOW) {
            return;
        }

        final WrapperPlayClientClickWindow click = new WrapperPlayClientClickWindow(event);
        if (sentFlying && !clickedAfterFlying) {
            clickedAfterFlying = true;
            windowClickedAfterFlying = click.getWindowId();
            slotClickedAfterFlying = click.getSlot();
        }

        // The client reads the rest of the key presses of the tick on the screen it just closed, so a hotbar or drop key
        // pressed right after the close key still clicks the slot under the cursor, after the close packet
        if (click.getWindowId() == PLAYER_INVENTORY_WINDOW && !inventoryOpen && !player.packetOrderProcessor.isClosingInventory()
                && flag(V.write(verbose(), KIND_INVENTORY_CLOSED).sint(click.getSlot()))) {
            countFlagForCancel();
        }

        if (System.currentTimeMillis() >= cancelClicksUntil || !shouldModifyPackets()) {
            return;
        }

        event.setCancelled(true);
        player.onPacketCancel();
        // The client already moved the items on its screen
        if (player.platformPlayer != null) {
            GrimAPI.INSTANCE.getScheduler().getEntityScheduler().execute(player.platformPlayer, GrimAPI.INSTANCE.getGrimPlugin(),
                    () -> player.platformPlayer.updateInventory(), null, 0);
        }
    }
}
