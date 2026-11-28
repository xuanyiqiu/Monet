package dev.monet.app.core.network

/** The server answered but the model could not translate: tokens and dictionary data may exist, the translation is blank. */
fun isDegraded(annotation: Annotation): Boolean = annotation.translation.isBlank()
