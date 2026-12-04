package com.liftanalyzer.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.liftanalyzer.R
import com.liftanalyzer.databinding.ActivityMainBinding
import com.liftanalyzer.models.LiftType

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.liftsRecycler.layoutManager = LinearLayoutManager(this)
        binding.liftsRecycler.adapter = LiftAdapter(LiftType.entries) { lift ->
            startActivity(Intent(this, RecordActivity::class.java).apply {
                putExtra("LIFT_TYPE", lift.name)
            })
        }
    }
}

class LiftAdapter(
    private val items: List<LiftType>,
    private val onClick: (LiftType) -> Unit
) : RecyclerView.Adapter<LiftAdapter.VH>() {

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val card:  MaterialCardView = view.findViewById(R.id.liftCard)
        val emoji: TextView         = view.findViewById(R.id.liftEmoji)
        val name:  TextView         = view.findViewById(R.id.liftName)
        val desc:  TextView         = view.findViewById(R.id.liftDesc)
        val hint:  TextView         = view.findViewById(R.id.liftHint)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_lift_card, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val lift = items[position]
        holder.emoji.text = lift.emoji
        holder.name.text  = lift.displayName
        holder.desc.text  = lift.description
        holder.hint.text  = "📷 ${lift.cameraHint}"
        holder.card.setOnClickListener { onClick(lift) }
    }
}
