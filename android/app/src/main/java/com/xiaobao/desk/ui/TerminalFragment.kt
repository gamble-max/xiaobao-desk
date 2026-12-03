package com.xiaobao.desk.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.xiaobao.desk.R
import com.xiaobao.desk.core.ConnectionState
import kotlinx.coroutines.launch

class TerminalFragment : Fragment() {

    private lateinit var tvNoticeBanner: TextView
    private lateinit var tvOutput: TextView
    private lateinit var svOutput: ScrollView
    private lateinit var etInput: EditText

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideBannerRunnable = Runnable {
        if (isAdded && ::tvNoticeBanner.isInitialized) {
            tvNoticeBanner.visibility = View.GONE
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_terminal, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val conn = (requireActivity() as MainActivity).connectionManager

        tvNoticeBanner = view.findViewById(R.id.tvTermNoticeBanner)
        tvOutput = view.findViewById(R.id.tvTerminalOutput)
        svOutput = view.findViewById(R.id.svTerminalOutput)
        etInput = view.findViewById(R.id.etTerminalInput)

        if (conn.connectionState.value == ConnectionState.CONNECTED) {
            conn.sendStreamEnable(false)
            if (tvOutput.text.isNullOrEmpty()) {
                conn.terminalClient.open(120, 36)
            }
        }

        view.findViewById<Button>(R.id.btnTermOpen).setOnClickListener {
            if (conn.connectionState.value != ConnectionState.CONNECTED) {
                showBanner("尚未连接到电脑，请先在连接页建立连接")
                return@setOnClickListener
            }
            conn.sendStreamEnable(false)
            conn.terminalClient.open(120, 36)
        }
        view.findViewById<Button>(R.id.btnTermClear).setOnClickListener {
            tvOutput.text = ""
        }
        view.findViewById<Button>(R.id.btnTermCtrlC).setOnClickListener {
            conn.terminalClient.sendStdin(byteArrayOf(0x03))
        }

        val sendAction = {
            val cmd = etInput.text?.toString().orEmpty()
            conn.terminalClient.sendCommand(cmd + "\r\n")
            etInput.setText("")
        }

        view.findViewById<Button>(R.id.btnTerminalSend).setOnClickListener { sendAction() }
        etInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                sendAction()
                true
            } else {
                false
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            conn.terminalClient.textFlow.collect { chunk ->
                if (chunk.contains("Terminal disabled by host configuration", ignoreCase = true)) {
                    showBanner("电脑没有开启远程终端，请在电脑客户端设置中开启")
                    return@collect
                }
                tvOutput.append(chunk)
                svOutput.post { svOutput.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun showBanner(msg: String) {
        if (!::tvNoticeBanner.isInitialized) return
        mainHandler.removeCallbacks(hideBannerRunnable)
        tvNoticeBanner.text = msg
        tvNoticeBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideBannerRunnable, 4500L)
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacks(hideBannerRunnable)
        super.onDestroyView()
    }
}
