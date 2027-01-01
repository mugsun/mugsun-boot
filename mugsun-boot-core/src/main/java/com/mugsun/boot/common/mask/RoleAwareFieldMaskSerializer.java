package com.mugsun.boot.common.mask;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;

/** Jackson 会复用序列化器。只绑定字段规则，每次写出时重新读取权限快照。 */
public final class RoleAwareFieldMaskSerializer extends ValueSerializer<String> {

	private final RoleAwareMaskProcessor processor;

	public RoleAwareFieldMaskSerializer() {
		this(null);
	}

	private RoleAwareFieldMaskSerializer(RoleAwareMaskProcessor processor) {
		this.processor = processor;
	}

	@Override
	public ValueSerializer<?> createContextual(SerializationContext context, BeanProperty property) {
		MaskField field = property == null ? null : property.getAnnotation(MaskField.class);
		return field == null ? this : new RoleAwareFieldMaskSerializer(FieldMaskConfig.processor(field.type()));
	}

	@Override
	public void serialize(String value, JsonGenerator generator, SerializationContext context) {
		String visible = processor == null ? null : processor.mask(value);
		if (visible == null) {
			generator.writeNull();
		} else {
			generator.writeString(visible);
		}
	}
}
