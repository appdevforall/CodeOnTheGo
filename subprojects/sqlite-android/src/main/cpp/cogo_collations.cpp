/*
 * Android's LOCALIZED and UNICODE collations, in our SQLite (ADFA-7948), with Android's settings (AOSP
 * external/sqlite android/sqlite3_android.cpp): LOCALIZED compares at primary strength, which ignores
 * case and accents, in the database's locale; UNICODE compares at the locale's own strength, in the
 * process's default locale.
 *
 * AOSP calls ICU's C library, which apps can't use before Android 13. These call java.text.Collator,
 * which is the same phone's ICU, with the same sort order data, through Java.
 */
#include "cogo_collations.h"

#include <stdlib.h>

namespace {

struct Collation {
	JavaVM* vm;
	jobject collator;  // a global reference to a java.text.Collator that only this connection uses
	jmethodID compare;
};

JNIEnv* environment(const Collation* collation) {
	JNIEnv* env = NULL;
	collation->vm->GetEnv((void**)&env, JNI_VERSION_1_4);
	return env;
}

// SQLite converts both texts to aligned UTF-16, the encoding these are registered with
int compare(void* data, int bytes1, const void* text1, int bytes2, const void* text2) {
	const Collation* collation = static_cast<const Collation*>(data);
	JNIEnv* env = environment(collation);
	jstring string1 = env->NewString(static_cast<const jchar*>(text1), bytes1 / 2);
	jstring string2 = string1 ? env->NewString(static_cast<const jchar*>(text2), bytes2 / 2) : NULL;
	int order = string2 ? env->CallIntMethod(collation->collator, collation->compare, string1, string2) : 0;
	if (env->ExceptionCheck()) {
		// Out of memory or stack. A collation can't report an error, and a wrong answer could put a row in the
		// wrong place in an index. SQLite rolls the unfinished transaction back at the next open.
		env->ExceptionDescribe();
		env->FatalError("java.text.Collator failed during an SQLite comparison");
	}
	env->DeleteLocalRef(string1);
	env->DeleteLocalRef(string2);
	return order;
}

void destroy(void* data) {
	Collation* collation = static_cast<Collation*>(data);
	environment(collation)->DeleteGlobalRef(collation->collator);
	free(collation);
}

// A new Collator for locale, or for the default locale if it is NULL. NULL, with a Java exception
// pending, if that fails.
jobject newCollator(JNIEnv* env, jclass collatorClass, jobject locale) {
	if (locale == NULL) {
		jmethodID getInstance = env->GetStaticMethodID(collatorClass, "getInstance", "()Ljava/text/Collator;");
		jobject collator = getInstance ? env->CallStaticObjectMethod(collatorClass, getInstance) : NULL;
		return env->ExceptionCheck() ? NULL : collator;
	}
	jmethodID getInstance =
		env->GetStaticMethodID(collatorClass, "getInstance", "(Ljava/util/Locale;)Ljava/text/Collator;");
	jobject collator = getInstance ? env->CallStaticObjectMethod(collatorClass, getInstance, locale) : NULL;
	if (env->ExceptionCheck()) return NULL;
	jmethodID setStrength = env->GetMethodID(collatorClass, "setStrength", "(I)V");
	if (setStrength) env->CallVoidMethod(collator, setStrength, 0 /* Collator.PRIMARY */);
	return env->ExceptionCheck() ? NULL : collator;
}

int registerCollation(JNIEnv* env, sqlite3* db, const char* name, jobject locale) {
	int err = SQLITE_ERROR;
	Collation* collation = NULL;
	jobject collator = NULL;
	jclass collatorClass = env->FindClass("java/text/Collator");
	if (collatorClass) collator = newCollator(env, collatorClass, locale);
	if (collator) collation = static_cast<Collation*>(calloc(1, sizeof(Collation)));
	if (collation && env->GetJavaVM(&collation->vm) == JNI_OK &&
		(collation->compare = env->GetMethodID(collatorClass, "compare", "(Ljava/lang/String;Ljava/lang/String;)I")) &&
		(collation->collator = env->NewGlobalRef(collator))) {
		err = sqlite3_create_collation_v2(db, name, SQLITE_UTF16_ALIGNED, collation, compare, destroy);
		// Unlike SQLite's other interfaces with a destructor, this one doesn't call it when it fails
		if (err != SQLITE_OK) env->DeleteGlobalRef(collation->collator);
	}
	if (err != SQLITE_OK) free(collation);
	if (env->ExceptionCheck()) {
		env->ExceptionDescribe();
		env->ExceptionClear();
	}
	env->DeleteLocalRef(collator);
	env->DeleteLocalRef(collatorClass);
	return err;
}

}  // namespace

int cogo_register_unicode_collation(JNIEnv* env, sqlite3* db) {
	return registerCollation(env, db, "UNICODE", NULL);
}

int cogo_register_localized_collation(JNIEnv* env, sqlite3* db, jobject locale) {
	return registerCollation(env, db, "LOCALIZED", locale);
}
