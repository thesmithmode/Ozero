package ru.ozero.app.util

import java.io.IOException

internal class InputTooLargeException(limit: Int) : IOException("Input is larger than $limit bytes")
