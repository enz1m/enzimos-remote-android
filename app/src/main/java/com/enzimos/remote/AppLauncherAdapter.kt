package com.enzimos.remote

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.recyclerview.widget.RecyclerView
import com.enzimos.remote.databinding.ItemAppLauncherBinding

data class AppLauncher(
    val appId: String,
    val label: String,
    @DrawableRes val iconRes: Int,
)

class AppLauncherAdapter(
    private val launchers: List<AppLauncher>,
    private val onLaunch: (String) -> Unit,
) : RecyclerView.Adapter<AppLauncherAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAppLauncherBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(launchers[position])
    }

    override fun getItemCount(): Int = launchers.size

    inner class ViewHolder(
        private val binding: ItemAppLauncherBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(launcher: AppLauncher) {
            binding.ivLauncherIcon.setImageResource(launcher.iconRes)
            binding.tvLauncherLabel.text = launcher.label
            binding.root.contentDescription = "Launch ${launcher.label}"
            binding.root.setOnClickListener {
                onLaunch(launcher.appId)
            }
        }
    }
}
