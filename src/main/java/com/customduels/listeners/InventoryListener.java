package com.customduels.listeners;

import com.customduels.CustomDuels;
import com.customduels.gui.DuelSetupGUI;
import com.customduels.managers.DuelManager;
import com.customduels.managers.DuelManager.DuelSetupState;
import com.customduels.managers.KitManager;
import com.customduels.objects.DuelSession;
import com.customduels.objects.DuelSettings;
import com.customduels.objects.Kit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.*;

import java.util.ArrayList;

/**
 * Routes DuelSetupGUI clicks and enforces in-combat inventory rules.
 *
 * <h3>Item movement in the player's own inventory during combat</h3>
 * Only external inventories (chests, ender chests, etc.) are blocked during
 * FREEZE/COMBAT; clicks inside the player's own inventory
 * ({@link InventoryType#PLAYER}) are allowed freely so players can
 * re-organise their hotbar mid-fight.
 */
public final class InventoryListener implements Listener {

    private final CustomDuels plugin;
    private final DuelManager  duelManager;
    private final KitManager   kitManager;

    public InventoryListener(final CustomDuels plugin) {
        this.plugin      = plugin;
        this.duelManager = plugin.getDuelManager();
        this.kitManager  = plugin.getKitManager();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Click routing
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryClick(final InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof final Player player)) return;

        final var topInv = event.getView().getTopInventory();

        // ── Route: DuelSetupGUI ───────────────────────────────────
        if (DuelSetupGUI.isDuelSetupGui(topInv)) {
            event.setCancelled(true);
            if (event.getClickedInventory() != topInv) return;
            final DuelSetupState state = duelManager.getGuiState(player.getUniqueId());
            if (state == null) { player.closeInventory(); return; }
            handleGuiClick(player, event.getSlot(), topInv, state);
            return;
        }

        // ── In-duel protection ────────────────────────────────────
        final DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;

        final DuelSession.Phase phase = session.getPhase();
        if (phase != DuelSession.Phase.FREEZE && phase != DuelSession.Phase.COMBAT) return;

        // Allow clicks inside the player's own inventory.
        // Only access to external inventories (chests, etc.) is blocked.
        final var clicked = event.getClickedInventory();
        if (clicked == null) { event.setCancelled(true); return; }

        final boolean isPlayerInv = clicked.getType() == InventoryType.PLAYER
                || clicked.getType() == InventoryType.CRAFTING; // crafting = 2×2 in survival

        if (!isPlayerInv) {
            event.setCancelled(true); // Block external containers
        }
        // Player's own inventory: allow free item movement
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryDrag(final InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof final Player player)) return;

        if (DuelSetupGUI.isDuelSetupGui(event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(final InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof final Player player)) return;
        if (DuelSetupGUI.isDuelSetupGui(event.getInventory())) {
            duelManager.clearGuiState(player.getUniqueId());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  GUI click logic
    // ═══════════════════════════════════════════════════════════════

    private void handleGuiClick(final Player player, final int slot,
                                final org.bukkit.inventory.Inventory inv,
                                final DuelSetupState state) {
        // ── Kit buttons: each kit declares its own gui-slot in kits.yml ──
        final var clickedKit = kitManager.getAllKits().stream()
                .filter(k -> k.getGuiSlot() == slot)
                .findFirst();
        if (clickedKit.isPresent()) {
            state.mode      = DuelSettings.DuelMode.KIT;
            state.kitId     = clickedKit.get().getId();
            state.randomKit = false; // explicit kit chosen — disable random
            DuelSetupGUI.refresh(plugin, inv, state);
            return;
        }

        // ── Fixed buttons: slots read from config.yml gui.buttons.* ──
        if (slot == DuelSetupGUI.slotOwnItems(plugin)) {
            state.mode  = DuelSettings.DuelMode.OWN_KEEP;
            state.kitId = null;
            DuelSetupGUI.refresh(plugin, inv, state);
            return;
        }

        if (slot == DuelSetupGUI.slotKeepToggle(plugin)
                && state.mode != DuelSettings.DuelMode.KIT) {
            state.mode = state.mode == DuelSettings.DuelMode.OWN_KEEP
                    ? DuelSettings.DuelMode.OWN_DROP
                    : DuelSettings.DuelMode.OWN_KEEP;
            DuelSetupGUI.refresh(plugin, inv, state);
            return;
        }

        if (slot == DuelSetupGUI.slotConfirm(plugin)) {
            if (!state.isReady()) {
                plugin.getLanguageManager().send(player, "duel.request.no-mode-selected");
                return;
            }
            player.closeInventory();
            duelManager.sendRequest(player, state);
            return;
        }

        // Random kit toggle
        if (slot == DuelSetupGUI.slotRandomKit(plugin)) {
            state.mode      = com.customduels.objects.DuelSettings.DuelMode.KIT;
            state.kitId     = null;
            state.randomKit = !state.randomKit;
            DuelSetupGUI.refresh(plugin, inv, state);
            return;
        }

        if (slot == DuelSetupGUI.slotArenaSelector(plugin)) {
            final var arenaNames = plugin.getArenaManager().getAllArenas()
                    .stream().map(com.customduels.objects.Arena::getName).toList();
            state.cycleArena(new java.util.ArrayList<>(arenaNames));
            DuelSetupGUI.refresh(plugin, inv, state);
            return;
        }

        if (slot == DuelSetupGUI.slotCancel(plugin)) {
            duelManager.clearGuiState(player.getUniqueId());
            player.closeInventory();
        }
    }

    /**
     * Prevents duel participants from opening containers (chests, barrels, etc.)
     * during the duel. Without this, players can stash kit items inside arena
     * chests and retrieve them later — bypassing the kit cleanup system.
     */
    @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryOpen(final org.bukkit.event.inventory.InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        final DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;

        final org.bukkit.event.inventory.InventoryType type = event.getInventory().getType();
        // Allow: player's own inventory, crafting grid, and the duel setup GUI
        if (type == org.bukkit.event.inventory.InventoryType.CRAFTING
                || type == org.bukkit.event.inventory.InventoryType.PLAYER
                || event.getInventory().getHolder() instanceof com.customduels.gui.DuelSetupGUI.Holder) {
            return;
        }
        event.setCancelled(true);
        plugin.getLanguageManager().send(player, "duel.no-container-access");
    }
}