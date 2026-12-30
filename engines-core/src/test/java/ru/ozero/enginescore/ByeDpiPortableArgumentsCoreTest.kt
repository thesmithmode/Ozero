package ru.ozero.enginescore

class ByeDpiPortableArgumentsCoreTest : ByeDpiPortableArgumentsTest() {
    override fun parse(command: String): List<String>? = ByeDpiPortableArguments.parse(command)
}

class ByeDpiPortableArgumentsBoundaryCoreTest : ByeDpiPortableArgumentsBoundaryTest() {
    override fun parse(command: String): List<String>? = ByeDpiPortableArguments.parse(command)
}

class ByeDpiPortableArgumentsMatrixCoreTest : ByeDpiPortableArgumentsMatrixTest() {
    override fun parse(command: String): List<String>? = ByeDpiPortableArguments.parse(command)
}

class ByeDpiPortableArgumentsValueShapeCoreTest : ByeDpiPortableArgumentsValueShapeTest() {
    override fun parse(command: String): List<String>? = ByeDpiPortableArguments.parse(command)
}
