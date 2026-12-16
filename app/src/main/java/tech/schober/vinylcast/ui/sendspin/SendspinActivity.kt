package tech.schober.vinylcast.ui.sendspin

import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import tech.schober.vinylcast.R
import tech.schober.vinylcast.sendspin.SendspinManager
import tech.schober.vinylcast.sendspin.SendspinPlayer

/** Lists Sendspin speakers: pick which ones to stream to, pair with them, and set their volume. */
class SendspinActivity : AppCompatActivity(), SendspinManager.Listener {

    private lateinit var manager: SendspinManager
    private lateinit var emptyView: TextView
    private val adapter = PlayerAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sendspin)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.sendspin_title)

        manager = SendspinManager.get(this)
        emptyView = findViewById(R.id.sendspin_empty)
        findViewById<RecyclerView>(R.id.sendspin_list).apply {
            layoutManager = LinearLayoutManager(this@SendspinActivity)
            adapter = this@SendspinActivity.adapter
            itemAnimator = null // rows rebind often; avoid flicker
        }
    }

    override fun onStart() {
        super.onStart()
        val enabled = PreferenceManager.getDefaultSharedPreferences(this).getBoolean(
            getString(R.string.prefs_key_sendspin_enabled), getString(R.string.prefs_default_sendspin_enabled).toBoolean()
        )
        emptyView.setText(if (enabled) R.string.sendspin_searching else R.string.sendspin_disabled)
        manager.addListener(this)
        manager.startDiscovery()
    }

    override fun onStop() {
        manager.removeListener(this)
        manager.stopDiscoveryIfIdle()
        super.onStop()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    override fun onPlayersChanged(players: List<SendspinPlayer>) {
        emptyView.visibility = if (players.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(players)
    }

    private fun showPairDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_sendspin_pair, null)
        val input = view.findViewById<EditText>(R.id.pair_token)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.sendspin_pair_title)
            .setMessage(R.string.sendspin_pair_message)
            .setView(view)
            .setPositiveButton(R.string.sendspin_pair, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val error = manager.addPairingToken(input.text.toString())
                if (error != null) {
                    input.error = error
                } else {
                    Toast.makeText(this, R.string.sendspin_pair_done, Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private inner class PlayerAdapter : ListAdapter<SendspinPlayer, PlayerHolder>(DIFF) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            PlayerHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_sendspin_player, parent, false))

        override fun onBindViewHolder(holder: PlayerHolder, position: Int) = holder.bind(getItem(position))
    }

    private inner class PlayerHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val selected = view.findViewById<CheckBox>(R.id.player_selected)
        private val textBlock = view.findViewById<View>(R.id.player_text)
        private val name = view.findViewById<TextView>(R.id.player_name)
        private val status = view.findViewById<TextView>(R.id.player_status)
        private val paired = view.findViewById<View>(R.id.player_paired)
        private val pair = view.findViewById<Button>(R.id.player_pair)
        private val drop = view.findViewById<Button>(R.id.player_drop)
        private val volumeRow = view.findViewById<View>(R.id.player_volume_row)
        private val mute = view.findViewById<CheckBox>(R.id.player_mute)
        private val volume = view.findViewById<SeekBar>(R.id.player_volume)
        private var player: SendspinPlayer? = null
        private var dragging = false

        init {
            selected.setOnCheckedChangeListener { _, checked ->
                val p = player ?: return@setOnCheckedChangeListener
                if (p.selected != checked) manager.setSelected(p.key, checked)
            }
            textBlock.setOnClickListener { if (selected.isEnabled) selected.toggle() }
            pair.setOnClickListener { showPairDialog() }
            drop.setOnClickListener { player?.connectionId?.let(manager::disconnect) }
            mute.setOnCheckedChangeListener { _, checked ->
                val p = player ?: return@setOnCheckedChangeListener
                if (p.muted != checked) p.connectionId?.let { manager.setMuted(it, checked) }
            }
            volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    player?.connectionId?.let { manager.setVolume(it, bar.progress) }
                }
            })
        }

        fun bind(p: SendspinPlayer) {
            player = null // suppress listeners while binding
            name.text = p.name
            status.text = p.statusText
            status.setTextColor(ContextCompat.getColor(itemView.context,
                if (p.hasError) R.color.colorAccent else R.color.colorSecondaryText))
            selected.isEnabled = p.canSelect
            selected.visibility = if (p.canSelect) View.VISIBLE else View.INVISIBLE
            selected.isChecked = p.selected
            paired.visibility = if (p.isPaired) View.VISIBLE else View.GONE
            pair.visibility = if (p.needsPairing) View.VISIBLE else View.GONE
            drop.visibility = if (p.isInbound) View.VISIBLE else View.GONE
            volumeRow.visibility = if (p.supportsVolume || p.supportsMute) View.VISIBLE else View.GONE
            mute.visibility = if (p.supportsMute) View.VISIBLE else View.GONE
            mute.isChecked = p.muted
            volume.visibility = if (p.supportsVolume) View.VISIBLE else View.INVISIBLE
            if (!dragging) volume.progress = p.volume
            player = p
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SendspinPlayer>() {
            override fun areItemsTheSame(a: SendspinPlayer, b: SendspinPlayer) = a.key == b.key
            override fun areContentsTheSame(a: SendspinPlayer, b: SendspinPlayer) = a == b
        }
    }
}
